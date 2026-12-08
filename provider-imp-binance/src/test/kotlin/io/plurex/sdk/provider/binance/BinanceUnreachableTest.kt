package io.plurex.sdk.provider.binance

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.ProviderSettings
import java.net.ServerSocket
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * The plugin for Binance when Binance cannot be reached: nobody listens where its requests go. It
 * is made and lists its host and venue all the same, a read fails with `UNAVAILABLE` and does not
 * hang, and a stream ends with `UNAVAILABLE`.
 *
 * These are tests of the plugin and not checks of the conformance suite: the suite's checks run
 * against the exchange itself, which cannot be made to go away.
 */
class BinanceUnreachableTest {
  /** A port of this machine that nothing listens on. */
  private val closed = ServerSocket(0).use { it.localPort }

  /** The plugin as a gateway makes it, with each of Binance's addresses set to the closed port. */
  private fun provider(): BinanceProvider {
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
    return BinanceProvider(ProviderSettings(BINANCE_ID, settings::get))
  }

  private val account = Credential.ApiKey(BINANCE_ID, "a-key", "a-secret")

  /** The code [call] fails with. It is given a quarter of a minute, and takes a moment. */
  private fun codeOf(call: suspend () -> Any?): String? = runBlocking {
    withTimeout(15.seconds) {
      (runCatching { call() }.exceptionOrNull() as? ExecutionHostException)?.error?.code
    }
  }

  @Test
  fun `it is made, and lists its host and its venue, without reaching Binance`() {
    provider().use { provider ->
      runBlocking {
        withTimeout(15.seconds) {
          assertThat(provider.hosts().single().host.id).isNotNull()
          assertThat(provider.venues().single().venue.id).isNotNull()
        }
      }
    }
  }

  @Test
  fun `a read fails as unavailable, and soon`() {
    provider().use { provider ->
      val host = runBlocking { provider.hosts().single() }
      val venue = runBlocking { provider.venues().single() }

      assertThat(codeOf { host.listMarkets() }).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { venue.listMarkets() }).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { host.listWallets(account) }).isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `a stream ends as unavailable, and soon`() {
    provider().use { provider ->
      val host = runBlocking { provider.hosts().single() }

      assertThat(codeOf { host.subscribeToOrders(account).toList() })
          .isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }
}
