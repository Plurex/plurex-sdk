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
 * Tests the Binance plugin when Binance cannot be reached, by sending its requests to a port where
 * nothing listens. The plugin can still be created, and it lists its host and its venue. Loading
 * their markets fails with `UNAVAILABLE` and does not hang. A host that has already loaded its
 * markets can still list them. Any call or stream for an account fails with `UNAVAILABLE`.
 *
 * These tests are separate from the conformance suite, because that suite can run against the real
 * exchange, which cannot be made unreachable.
 */
class BinanceUnreachableTest {
  /** A local port on which nothing is listening. */
  private val closed = ServerSocket(0).use { it.localPort }

  /** Settings that point every Binance address at the closed port. */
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

  /** The plugin, created as a gateway creates it. */
  private fun provider() = BinanceProvider(settings())

  private val account = Credential.ApiKey(BINANCE_ID, "a-key", "a-secret")

  /**
   * The error code that [call] fails with. The limit is 15 seconds, but it should fail almost at
   * once.
   */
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
