package io.plurex.sdk.provider.valr

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.VenueConformanceConfig
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.contract.ContractCheckingExecutionVenue
import io.plurex.sdk.execution.name
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Runs the venue conformance suite against VALR's venue. VALR's market data is held in memory, and
 * every answer is checked against the contract's rules. The markets move while the suite runs.
 */
class ValrVenueConformanceTest {
  private val valr = FakeValrMarketData().withVenueMarkets()
  private val venue = ContractCheckingExecutionVenue(warmVenue(valr))
  private val config =
      VenueConformanceConfig(
          patience = 300.milliseconds,
          streamPatience = 2000.milliseconds,
          quietPatience = 300.milliseconds,
      )

  private fun assess(credential: Credential?) = runBlocking {
    val market = launch {
      while (true) {
        valr.tick()
        delay(5.milliseconds)
      }
    }
    try {
      VenueConformance.assess(venue, credential, config)
    } finally {
      market.cancelAndJoin()
    }
  }

  @Test
  fun `the venue conforms without a key, in a spot market and a perpetual`() {
    val report = assess(credential = null)

    assertThat(report.failed.map { "${it.check.name}: ${it.result}" }, report.format()).isEmpty()
    assertThat(report.conforms, report.format()).isTrue()
    assertThat(report.markets.map { it.instrument.name() })
        .containsExactlyInAnyOrder("BTC-ZAR-SPOT", "BTC-USDT-PERP")
    assertThat(valr.sockets.none { it.signed }).isTrue()
    assertThat(valr.streams() == 0).isTrue()
  }

  @Test
  fun `the venue conforms with a key, which every socket is signed with`() {
    val report = assess(Credential.ApiKey(VALR_ID, "read-key", "read-secret"))

    assertThat(report.failed.map { "${it.check.name}: ${it.result}" }, report.format()).isEmpty()
    assertThat(report.conforms, report.format()).isTrue()
    assertThat(valr.sockets.isNotEmpty() && valr.sockets.all { it.signed }).isTrue()
  }
}
