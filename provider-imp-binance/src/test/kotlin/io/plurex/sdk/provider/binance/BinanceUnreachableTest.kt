package io.plurex.sdk.provider.binance

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.provider.binance.client.BinanceClient
import io.plurex.sdk.provider.binance.client.BinanceEndpoints
import java.net.ServerSocket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * The plugin for Binance when Binance cannot be reached: nobody listens where its requests go. It
 * is made all the same. It lists its host and its venue, and to load their markets fails with
 * `UNAVAILABLE` and does not hang. A host that has its markets still reads them while Binance is
 * away, and a call or a stream on an account fails with `UNAVAILABLE`.
 *
 * These are tests of the plugin and not checks of the conformance suite: the suite's checks run
 * against the exchange itself, which cannot be made to go away.
 */
class BinanceUnreachableTest {
  /** A port of this machine that nothing listens on. */
  private val closed = ServerSocket(0).use { it.localPort }

  /** Settings with each of Binance's addresses set to the closed port. */
  private fun settings(): ProviderSettings {
    val rest = "http://127.0.0.1:$closed"
    val stream = "ws://127.0.0.1:$closed"
    val settings =
        mapOf(
            "PLUREX_PROVIDER_BINANCE_SPOT_REST_URL" to rest,
            "PLUREX_PROVIDER_BINANCE_SPOT_STREAM_URL" to stream,
            "PLUREX_PROVIDER_BINANCE_SPOT_WS_API_URL" to stream,
            "PLUREX_PROVIDER_BINANCE_USDM_REST_URL" to rest,
            "PLUREX_PROVIDER_BINANCE_USDM_STREAM_URL" to stream,
            "PLUREX_PROVIDER_BINANCE_COINM_REST_URL" to rest,
            "PLUREX_PROVIDER_BINANCE_COINM_STREAM_URL" to stream)
    return ProviderSettings(BINANCE_ID, settings::get)
  }

  /** The plugin as a gateway makes it. */
  private fun provider() = BinanceProvider(settings())

  private val account = Credential.ApiKey(BINANCE_ID, "a-key", "a-secret")

  /** The code [call] fails with. It is given a quarter of a minute, and takes a moment. */
  private fun codeOf(call: suspend () -> Any?): String? = runBlocking {
    withTimeout(15.seconds) {
      (runCatching { call() }.exceptionOrNull() as? ExecutionHostException)?.error?.code
    }
  }

  @Test
  fun `it lists its host and its venue while Binance is away, and says soon that no market can be loaded`() {
    provider().use { provider ->
      assertThat(codeOf { provider.hosts().single().refreshMarkets(Duration.INFINITE) })
          .isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { provider.venues().single().refreshMarkets(Duration.INFINITE) })
          .isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `once its markets are loaded, they are read while Binance is away, and an account is not`() {
    BinanceClient(BinanceEndpoints.from(settings())).use { client ->
      val host = BinanceExecutionHost(client, warmMarkets(FakeBinanceExchangeInfo()))

      assertThat(runBlocking { host.listMarkets() }.items.isEmpty()).isFalse()
      assertThat(codeOf { host.listWallets(account) }).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { host.subscribeToOrders(account).toList() })
          .isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }
}
