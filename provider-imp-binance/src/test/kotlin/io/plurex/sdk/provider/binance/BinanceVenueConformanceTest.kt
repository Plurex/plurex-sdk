package io.plurex.sdk.provider.binance

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.VenueConformanceConfig
import io.plurex.sdk.execution.contract.ContractCheckingExecutionVenue
import io.plurex.sdk.execution.name
import java.time.format.DateTimeFormatter
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The venue's conformance suite over Binance's venue, with Binance's market data in memory and
 * every answer held to the contract's rules. The markets move as the suite runs.
 */
class BinanceVenueConformanceTest {
  private val binance = FakeBinanceMarketData()
  private val venue = ContractCheckingExecutionVenue(warmVenue(binance))
  private val config =
      VenueConformanceConfig(
          patience = 300.milliseconds,
          streamPatience = 2000.milliseconds,
          quietPatience = 300.milliseconds,
      )

  @Test
  fun `the venue conforms, in a market of each kind of instrument it lists`() {
    val delivery = DateTimeFormatter.BASIC_ISO_DATE.format(nextDelivery(Clock.System))
    val report = runBlocking {
      val market = launch {
        while (true) {
          binance.tick()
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
            "BTC-USDT-FUT_$delivery",
            "BTC-USD-FUTINV_$delivery",
        )
    // What is skipped is only what is of a venue that takes a credential.
    assertThat(report.skipped.map { it.check.name }, report.format())
        .containsExactlyInAnyOrder(
            "A call without the credential the venue requires is refused",
            "A credential the venue does not accept is refused",
        )
    assertThat(report.records.count { it.passed }).isEqualTo(156)
    // No stream outlives the check that opened it.
    assertThat(binance.streams()).isEqualTo(0)
  }
}
