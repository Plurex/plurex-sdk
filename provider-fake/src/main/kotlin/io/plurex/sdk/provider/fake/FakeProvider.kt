package io.plurex.sdk.provider.fake

import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.FakeExecutionVenue
import io.plurex.sdk.conformance.FakePaperHost
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.ProviderFactory
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.venue.ExecutionVenue
import java.math.BigDecimal
import java.net.ProxySelector
import kotlin.concurrent.fixedRateTimer

/**
 * A provider plugin of an exchange that is not there: everything it offers is in memory, and it
 * calls nobody. The examples of the Kotlin and the Python client are run against a gateway that has
 * it, so that each one runs as it is written, with no key and no network. It is published nowhere
 * and is in no image.
 *
 * It stands in for what the examples name:
 * - the host `bybit`, with one account, whose API key is [KEY] and [SECRET];
 * - the paper host `bybit-paper`, which says it simulates `bybit`, with one account, whose paper
 *   API key is [PAPER_KEY] and [SECRET];
 * - the venue `bybit`, which both hosts name for their markets, and which takes no credential.
 *
 * Each account starts with funds enough for the examples' orders. The top of each host's order book
 * never moves, so a limit order below it rests and a market order fills at it. The venue's markets
 * move a little every second, so a stream that is open keeps getting updates.
 */
class FakeProvider : Provider {
  private val venue = FakeExecutionVenue(id = VENUE)

  private val ticking =
      fixedRateTimer("fake-venue", daemon = true, initialDelay = 1_000, period = 1_000) {
        venue.tick()
      }

  private val hosts: List<ExecutionHost> =
      listOf(
          exchange(Credential.ApiKey(HOST, KEY, SECRET)),
          FakePaperHost(exchange(Credential.PaperApiKey(PAPER_HOST, PAPER_KEY, SECRET))))

  override suspend fun hosts(): List<ExecutionHost> = hosts

  override suspend fun venues(): List<ExecutionVenue> = listOf(venue)

  override fun close() = ticking.cancel()

  private fun exchange(account: Credential) =
      FakeExecutionHost(
          account = account,
          markets = FakeExecutionHost.MARKETS.map { it.copy(venueId = VENUE) },
          usdt = BigDecimal("10000"),
          btc = BigDecimal("0.1"),
          models = HOST,
          venueId = VENUE)

  companion object {
    const val HOST = "bybit"
    const val PAPER_HOST = "bybit-paper"
    const val VENUE = "bybit"
    const val KEY = "example-key"
    const val PAPER_KEY = "plxp_example-key"
    const val SECRET = "example-secret"
  }
}

/** What a gateway finds the plugin by. It has no setting, and calls nobody. */
class FakeProviderFactory : ProviderFactory {
  override val providerId = "fake"

  override fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider =
      FakeProvider()
}
