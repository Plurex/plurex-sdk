package io.plurex.sdk.provider.bybit

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.VenueConformanceConfig
import io.plurex.sdk.execution.contract.ContractCheckingExecutionVenue
import io.plurex.sdk.execution.name
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Runs the venue conformance suite against Bybit's venue. Bybit's market data is held in memory,
 * and every answer is checked against the contract's rules. The markets move while the suite runs.
 */
class BybitVenueConformanceTest {
  private val bybit = FakeBybitMarketData().apply { withVenueMarkets() }
  private val venue = ContractCheckingExecutionVenue(warmVenue(bybit))
  private val config =
      VenueConformanceConfig(
          patience = 300.milliseconds,
          streamPatience = 2000.milliseconds,
          quietPatience = 300.milliseconds,
      )

  @Test
  fun `the venue conforms, in a market of each kind of instrument it lists`() {
    val report = runBlocking {
      val market = launch {
        while (true) {
          bybit.tick()
          delay(5.milliseconds)
        }
      }
      try {
        VenueConformance.assess(venue, credential = null, config)
      } finally {
        market.cancelAndJoin()
      }
    }

    assertThat(report.failed.map { "${it.check.name}: ${it.result}" }, report.format()).isEmpty()
    assertThat(report.conforms, report.format()).isTrue()
    assertThat(report.markets.map { it.instrument.name() })
        .containsExactlyInAnyOrder(
            "BTC-USDT-SPOT",
            "BTC-USDT-PERP",
            "BTC-USD-PERPINV",
            "BTC-USDT-FUT_20261225",
            "BTC-USD-FUTINV_20261225",
        )
    // Every stream was closed by the check that opened it.
    assertThat(bybit.streams()).isEqualTo(0)
  }
}
