package io.plurex.sdk.conformance.live

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.FakeExecutionVenue
import io.plurex.sdk.conformance.VenueCheckScope
import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.VenueConformanceConfig
import io.plurex.sdk.conformance.VenueFault
import io.plurex.sdk.execution.Instrument
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class VenueLiveRunTest {
  private fun env(vararg set: Pair<String, String>): Environment = { name -> set.toMap()[name] }

  private fun messageOf(call: () -> Any?): String? = runCatching(call).exceptionOrNull()?.message

  private val quick = VenueLiveRun(patience = 300.milliseconds, quietPatience = 100.milliseconds)

  @Test
  fun `nothing set is the whole run, with the suite's own waits`() {
    val suite = VenueConformanceConfig()

    val run = VenueLiveRun.from(env())

    assertThat(run)
        .isEqualTo(
            VenueLiveRun(
                markets = emptyList(),
                scopes = VenueCheckScope.entries.toSet(),
                patience = suite.patience,
                quietPatience = suite.quietPatience,
                pause = suite.pause))
    assertThat(run.config()).isEqualTo(suite)
  }

  @Test
  fun `each variable changes its own setting and no other`() {
    val whole = VenueLiveRun.from(env())

    assertThat(VenueLiveRun.from(env(VenueLiveRun.MARKETS to "BTC-USDT-SPOT, ETH-USDT-PERP")))
        .isEqualTo(
            whole.copy(
                markets = listOf(Instrument.Spot("BTC", "USDT"), Instrument.Perp("ETH", "USDT"))))
    assertThat(VenueLiveRun.from(env(VenueLiveRun.SCOPES to "streams,Order_Books")))
        .isEqualTo(whole.copy(scopes = setOf(VenueCheckScope.STREAMS, VenueCheckScope.ORDER_BOOKS)))
    assertThat(VenueLiveRun.from(env(VenueLiveRun.PATIENCE_SECONDS to "20")))
        .isEqualTo(whole.copy(patience = 20.seconds))
    assertThat(VenueLiveRun.from(env(VenueLiveRun.QUIET_SECONDS to "90")))
        .isEqualTo(whole.copy(quietPatience = 90.seconds))
    assertThat(VenueLiveRun.from(env(VenueLiveRun.PAUSE_MILLIS to "250")))
        .isEqualTo(whole.copy(pause = 250.milliseconds))
    assertThat(VenueLiveRun.from(env(VenueLiveRun.MARKETS to " ", VenueLiveRun.SCOPES to "")))
        .isEqualTo(whole)
  }

  @Test
  fun `a value that cannot be read fails, naming its variable`() {
    assertThat(messageOf { VenueLiveRun.from(env(VenueLiveRun.MARKETS to "BTCUSDT")) })
        .isNotNull()
        .contains("${VenueLiveRun.MARKETS} names 'BTCUSDT'")
    assertThat(messageOf { VenueLiveRun.from(env(VenueLiveRun.SCOPES to "orders")) })
        .isNotNull()
        .contains("${VenueLiveRun.SCOPES} names 'orders'")
    assertThat(messageOf { VenueLiveRun.from(env(VenueLiveRun.QUIET_SECONDS to "0")) })
        .isNotNull()
        .contains(VenueLiveRun.QUIET_SECONDS)
  }

  @Test
  fun `a wait for a stream to open is at least as long as the wait for a refusal`() {
    val suite = VenueConformanceConfig()

    assertThat(VenueLiveRun(patience = 90.seconds).config().streamPatience).isEqualTo(90.seconds)
    assertThat(VenueLiveRun(patience = 1.seconds).config().streamPatience)
        .isEqualTo(suite.streamPatience)
  }

  @Test
  fun `a run of the scopes asked for is published apart from a host's report`(@TempDir dir: Path) {
    val run = quick.copy(scopes = setOf(VenueCheckScope.DESCRIPTION, VenueCheckScope.FUNDING))

    val report = runBlocking {
      VenueConformance.assess(FakeExecutionVenue(), null, run.config(), run::select)
    }
    val file = report.publish(dir)

    assertThat(report.records.map { it.check.scope }.toSet()).isEqualTo(run.scopes)
    assertThat(file.fileName.toString()).isEqualTo("venue-fake-venue.txt")
    assertThat(Files.readString(file)).isEqualTo(report.format())
    assertThat(report.nothingFailed).isTrue()
    // A run of some scopes leaves the other checks out, so it does not say that the venue conforms.
    assertThat(messageOf { report.requireConforms(file) }).isNotNull().contains("not a full run")
  }

  @Test
  fun `a venue that does not conform fails the run, naming the checks that failed`(
      @TempDir dir: Path
  ) {
    val run = quick.copy(scopes = setOf(VenueCheckScope.ORDER_BOOKS))
    val venue = FakeExecutionVenue(setOf(VenueFault.CROSSES_THE_BOOK))

    val report = runBlocking { VenueConformance.assess(venue, null, run.config(), run::select) }
    val file = report.publish(dir)

    assertThat(report.failed.map { it.check.name })
        .containsExactly("The order book of BTC-USDT-SPOT is read in full")
    assertThat(messageOf { report.requireConforms(file) })
        .isNotNull()
        .contains("fake-venue does not conform. Failed checks (1): The order book of BTC-USDT-SPOT")
  }
}
