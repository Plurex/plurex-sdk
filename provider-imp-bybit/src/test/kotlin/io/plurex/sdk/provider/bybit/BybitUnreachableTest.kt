package io.plurex.sdk.provider.bybit

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.provider.bybit.client.BybitV5Client
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * The plugin for Bybit when Bybit cannot be reached: nobody listens where its requests go. It is
 * made all the same. It lists its host and its venue only once their markets are loaded, and until
 * then fails with `UNAVAILABLE` and does not hang. A host that has its markets still reads them
 * while Bybit is away, and a call or a stream on an account fails with `UNAVAILABLE`.
 *
 * These are tests of the plugin and not checks of the conformance suite: the suite's checks run
 * against the exchange itself, which cannot be made to go away.
 */
class BybitUnreachableTest {
  /** A port of this machine that nothing listens on. */
  private val closed = ServerSocket(0).use { it.localPort }

  /**
   * The engine the plugin's own client uses, set up as that client sets it up, and sent through a
   * proxy at the closed port: Bybit's address is not a setting, and this is how a request to it
   * finds nobody.
   */
  private fun unreachable(): HttpClient =
      HttpClient(OkHttp) {
        expectSuccess = false
        engine {
          config {
            retryOnConnectionFailure(false)
            proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", closed)))
          }
        }
        install(WebSockets)
        install(HttpTimeout) {
          requestTimeoutMillis = 30_000
          connectTimeoutMillis = 30_000
          socketTimeoutMillis = 30_000
        }
      }

  /** The plugin over its own client, which the test closes with it. */
  private class Made(val provider: BybitProvider, private val http: HttpClient) : AutoCloseable {
    suspend fun hosts() = provider.hosts()

    suspend fun venues() = provider.venues()

    override fun close() {
      provider.close()
      http.close()
    }
  }

  private fun provider(): Made {
    val http = unreachable()
    val client = BybitV5Client(httpClient = http)
    return Made(BybitProvider(client, client), http)
  }

  private val account = Credential.ApiKey(BYBIT_ID, "a-key", "a-secret")

  /** The code [call] fails with. It is given a quarter of a minute, and takes a moment. */
  private fun codeOf(call: suspend () -> Any?): String? = runBlocking {
    withTimeout(15.seconds) {
      (runCatching { call() }.exceptionOrNull() as? ExecutionHostException)?.error?.code
    }
  }

  @Test
  fun `it is made, and lists neither its host nor its venue while Bybit is away, and says so soon`() {
    provider().use { provider ->
      assertThat(codeOf { provider.hosts() }).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { provider.venues() }).isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `once its markets are loaded, they are read while Bybit is away, and an account is not`() {
    unreachable().use { http ->
      val host =
          BybitExecutionHost(
              BybitV5Client(httpClient = http),
              warmMarkets(FakeBybitV5Client().apply { withMarkets() }))

      assertThat(runBlocking { host.listMarkets() }.items.isEmpty()).isFalse()
      assertThat(codeOf { host.listWallets(account) }).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { host.subscribeToOrders(account).toList() })
          .isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }
}
