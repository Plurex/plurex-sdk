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

/**
 * The longest time to wait for a connection through one route when there may be another route to
 * try.
 */
private val CONNECT_LIMIT = 10.seconds

/**
 * The HTTP client that a provider plugin calls its exchange with, for its requests and for its
 * streams. A request that does not finish within [timeout] fails. An error status is returned as a
 * normal response, and this client never throws for it.
 *
 * [proxies] chooses the routes that connections take, as in
 * [io.plurex.sdk.execution.ProviderFactory.create]. When it is null, connections are made as the
 * JVM is set up to. When several routes are listed for an address, they are tried in order. Each is
 * tried only when no connection could be made through the one before. If a connection is made and
 * then lost before it answers, its route is tried after the others from then on, until a connection
 * is made through it again.
 *
 * A request is written only to a connection that was made, and is never written a second time. It
 * is not sent again by another route, or after its connection is lost, or because the response says
 * to try again at once.
 */
fun exchangeHttpClient(proxies: ProxySelector? = null, timeout: Duration = 30.seconds): HttpClient =
    HttpClient(OkHttp) {
      expectSuccess = false
      engine {
        config {
          // OkHttp must never resend a request that may already have been sent.
          retryOnConnectionFailure(false)
          addNetworkInterceptor(::withoutRetryAtOnce)
          if (proxies != null) {
            proxySelector(proxies)
            // Without this, the next route is tried at the same time when the first is slow to
            // connect.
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
 * Removes the `Retry-After` header from a 503 response when its value is 0. OkHttp resends the
 * request when it sees that header, even when its retries are turned off. The exchange may have
 * accepted an order all the same, so it must not be sent twice.
 */
private fun withoutRetryAtOnce(chain: Interceptor.Chain): Response {
  val answer = chain.proceed(chain.request())
  return if (answer.code != HttpStatusCode.ServiceUnavailable.value) answer
  else if (answer.header(HttpHeaders.RetryAfter)?.trim()?.toLongOrNull() != 0L) answer
  else answer.newBuilder().removeHeader(HttpHeaders.RetryAfter).build()
}
