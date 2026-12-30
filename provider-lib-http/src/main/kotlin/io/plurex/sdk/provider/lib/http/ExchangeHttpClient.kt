package io.plurex.sdk.provider.lib.http

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import java.net.ProxySelector
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import okhttp3.Interceptor
import okhttp3.Response

/** The longest wait for one way out to connect, when there may be another to try. */
private val CONNECT_LIMIT = 10.seconds

/**
 * The client a provider plugin calls its exchange with, for its requests and for its streams. A
 * request that is not over within [timeout] fails. A status that is an error is answered as it is,
 * and thrown by nothing here.
 *
 * Connections leave by [proxies], as [io.plurex.sdk.execution.ProviderFactory.create] is given it,
 * or as the JVM is set up to when it is null. When several ways are listed for an address, they are
 * tried in their order, each only once the one before could not be connected through. A way whose
 * connection was made and then lost before it answered is tried after the others from then on,
 * until it is connected through again. A request is written only to a connection that was made, and
 * is never written a second time: not by another way out, not after its connection is lost, and not
 * because the answer says to try again at once.
 */
fun exchangeHttpClient(proxies: ProxySelector? = null, timeout: Duration = 30.seconds): HttpClient =
    HttpClient(OkHttp) {
      expectSuccess = false
      engine {
        config {
          // A request that may have been sent is never sent again by the engine.
          retryOnConnectionFailure(false)
          addNetworkInterceptor(::withoutRetryAtOnce)
          if (proxies != null) {
            proxySelector(proxies)
            // Otherwise the next way is tried beside the first when that is slow to connect.
            fastFallback(false)
          }
        }
      }
      install(WebSockets)
      install(HttpTimeout) {
        requestTimeoutMillis = timeout.inWholeMilliseconds
        connectTimeoutMillis =
            (if (proxies == null) timeout else minOf(timeout, CONNECT_LIMIT)).inWholeMilliseconds
        socketTimeoutMillis = timeout.inWholeMilliseconds
      }
    }

/**
 * An answer of 503 that says to try again after no time at all, without saying so. OkHttp sends the
 * request again when it reads that, whatever it is told about retries, and an order may have been
 * taken all the same.
 */
private fun withoutRetryAtOnce(chain: Interceptor.Chain): Response {
  val answer = chain.proceed(chain.request())
  return if (answer.code != HttpStatusCode.ServiceUnavailable.value) answer
  else if (answer.header(HttpHeaders.RetryAfter)?.trim()?.toLongOrNull() != 0L) answer
  else answer.newBuilder().removeHeader(HttpHeaders.RetryAfter).build()
}
