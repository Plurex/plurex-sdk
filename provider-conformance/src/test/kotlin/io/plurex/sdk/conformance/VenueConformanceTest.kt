package io.plurex.sdk.conformance

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.StreamGroup
import io.plurex.sdk.execution.venue.Venue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

private const val SPOT = "BTC-USDT-SPOT"
private const val PERP = "BTC-USDT-PERP"

class VenueConformanceTest {
  /**
   * The present time, moved to the middle of an hour. The suite allows for a clock that is a minute
   * out, so it would not report a wrong candle that is about to end.
   */
  private val clock =
      object : Clock {
        private val moved =
            30.minutes - (Clock.System.now().epochSeconds % 1.hours.inWholeSeconds).seconds

        override fun now(): Instant = Clock.System.now() + moved
      }

  /**
   * Waiting times that are long enough for a loaded machine. Only [quietPatience] is ever waited
   * out in full, by a test of a market where nothing happens.
   */
  private val config =
      VenueConformanceConfig(
          patience = 10.seconds,
          streamPatience = 10.seconds,
          quietPatience = 10.seconds,
          clock = clock,
      )

  private val quietPatience = 300.milliseconds

  /**
   * Runs the suite against [venue], with a key if the venue takes one. The markets move during the
   * run, as on a busy exchange, unless it is [quiet].
   */
  private fun assess(
      venue: FakeExecutionVenue,
      quiet: Boolean = false,
      config: VenueConformanceConfig = this.config,
      select: (VenueCheck) -> Boolean = { true },
  ): VenueConformanceReport = runBlocking {
    val market = launch {
      while (!quiet) {
        venue.tick()
        delay(5.milliseconds)
      }
    }
    try {
      val credential = venue.venue.credential?.let { FakeExecutionVenue.ACCOUNT }
      VenueConformance.assess(
          venue,
          credential,
          if (quiet) config.copy(quietPatience = quietPatience) else config,
          select)
    } finally {
      market.cancelAndJoin()
    }
  }

  private fun namesOf(records: List<VenueCheckRecord>) = records.map { it.check.name }

  private fun messageOf(report: VenueConformanceReport, check: String): String =
      when (val result = report.records.single { it.check.name == check }.result) {
        is CheckResult.Passed -> result.message
        is CheckResult.Failed -> result.message
        is CheckResult.Skipped -> result.reason
      }

  /** The checks that fail on a venue that gets [fault] wrong. */
  private fun failedWith(
      vararg fault: VenueFault,
      required: Boolean = false,
      quiet: Boolean = false,
  ): List<String> {
    val credential = FakeExecutionVenue.REQUIRED.takeIf { required }
    val venue =
        FakeExecutionVenue(clock = clock::now, faults = fault.toSet(), credential = credential)
    val report = assess(venue, quiet)
    assertThat(venue.streams(), name = "streams still followed").isEqualTo(0)
    assertThat(report.conforms).isFalse()
    return namesOf(report.failed)
  }

  private val credentialChecks =
      listOf(
          "A call without the credential the venue requires is refused",
          "A credential the venue does not accept is refused",
          "A venue that requires no credential answers whether or not a credential is sent")

  @Test
  fun `a venue that does what it declares conforms, with no stream left open`() {
    val venue = FakeExecutionVenue(clock = clock::now)

    val report = assess(venue)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.fixtures).isEmpty()
    assertThat(report.conforms).isTrue()
    assertThat(report.notes).isEmpty()
    // One market of each kind: the most traded one that is trading.
    assertThat(report.markets.map { it.instrument })
        .containsExactly(FakeExecutionVenue.BTC_SPOT, FakeExecutionVenue.BTC_PERP)
    // The venue takes no credential, so the checks that require or refuse one are skipped.
    assertThat(namesOf(report.skipped))
        .containsExactlyInAnyOrder(*credentialChecks.take(2).toTypedArray())
    val planned =
        VenueConformance.checks(venue.venue, report.markets, FakeExecutionVenue.MARKETS, config)
    assertThat(namesOf(report.records)).isEqualTo(planned.map { it.name })
    assertThat(namesOf(report.records).toSet().size).isEqualTo(report.records.size)
    assertThat(report.records.map { it.check.scope }.toSet())
        .isEqualTo(VenueCheckScope.entries.toSet())
    assertThat(venue.streams()).isEqualTo(0)
  }

  @Test
  fun `every stream of a busy market is seen to update, and a kept book agrees with the book read`() {
    val report = assess(FakeExecutionVenue(clock = clock::now))

    val streams = namesOf(report.records).filter { it.endsWith("sends a reset, then updates") }
    assertThat(streams.size).isEqualTo(16)
    for (stream in streams) {
      assertThat(messageOf(report, stream), name = stream).contains("a reset, then ")
    }
    assertThat(messageOf(report, "The order book stream of $SPOT sends a reset, then updates"))
        .contains("the order book kept from the stream agrees with the order book read")
    assertThat(
            messageOf(report, "The best bid and ask stream of $SPOT sends a reset, then updates"))
        .contains("it agrees with the order book it is made from")
    assertThat(messageOf(report, "The mark price stream of $PERP sends a reset, then updates"))
        .contains("it agrees with the price read")
  }

  @Test
  fun `a quiet venue conforms, and each stream says that no update was seen`() {
    val report = assess(FakeExecutionVenue(clock = clock::now), quiet = true)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    val streams = namesOf(report.records).filter { it.endsWith("sends a reset, then updates") }
    assertThat(streams).isNotEmpty()
    for (stream in streams) {
      assertThat(messageOf(report, stream), name = stream)
          .contains("a reset, and no update within 300ms")
    }
  }

  @Test
  fun `candles made from trades are held against the trades read beside them`() {
    val candles = "The MINUTE_1 traded candle stream of $SPOT sends a reset, then updates"

    val report = assess(FakeExecutionVenue(clock = clock::now), quiet = true) { it.name == candles }

    assertThat(messageOf(report, candles))
        .contains("candles agree with the trades they are made from")
    assertThat(failedWith(VenueFault.MAKES_CANDLES_UNLIKE_THEIR_TRADES, quiet = true))
        .containsExactly(candles)
  }

  @Test
  fun `a request that is refused reaches the exchange with nothing`() {
    val venue = FakeExecutionVenue(clock = clock::now, credential = FakeExecutionVenue.REQUIRED)

    val report =
        assess(venue, quiet = true) {
          it.name.contains("cannot serve") ||
              it.name.contains("not supported") ||
              it.scope == VenueCheckScope.CREDENTIALS
        }

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.records.size).isEqualTo(15)
    assertThat(venue.reached).isEmpty()
  }

  @Test
  fun `a venue that requires a credential conforms with it, and is not run without`() {
    val venue = FakeExecutionVenue(clock = clock::now, credential = FakeExecutionVenue.REQUIRED)

    val report = assess(venue)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(namesOf(report.skipped)).containsExactly(credentialChecks[2])

    val without = runBlocking {
      VenueConformance.assess(venue, credential = null, config.copy(quietPatience = quietPatience))
    }

    assertThat(without.conforms).isFalse()
    assertThat(without.records).isEmpty()
    assertThat(without.fixtures.map { it.name }).containsExactly("The venue's credential")
    assertThat(without.format()).contains("requires a credential for fake, and none was given")
  }

  @Test
  fun `a venue that takes a credential and does not require it conforms with one and with none`() {
    val venue = FakeExecutionVenue(clock = clock::now, credential = FakeExecutionVenue.OPTIONAL)

    val with = assess(venue)
    val without = runBlocking {
      VenueConformance.assess(venue, credential = null, config.copy(quietPatience = quietPatience))
    }

    for (report in listOf(with, without)) {
      assertThat(namesOf(report.failed), name = report.format()).isEmpty()
      assertThat(namesOf(report.skipped)).containsExactly(credentialChecks[0])
    }
  }

  @Test
  fun `a venue with a best bid and ask and no book conforms`() {
    val feed =
        FakeExecutionVenue(
            clock = clock::now,
            markets = FakeExecutionVenue.MARKETS.filter { it.data.orderBookL2 == null },
            streamGroups = listOf(StreamGroup(FakeExecutionVenue.SPOT_GROUP)))

    val report = assess(feed)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.markets.map { it.instrument }).containsExactly(FakeExecutionVenue.SOL_SPOT)
    assertThat(namesOf(report.records))
        .contains("The best bid and ask stream sends a reset for each of 2 markets of spot")
    val aboutOrderBooks =
        namesOf(report.records).filter {
          it.contains("order book") && !it.endsWith("match its order book if it has one")
        }
    assertThat(aboutOrderBooks).isEmpty()
  }

  @Test
  fun `the markets asked for are checked in, and a kind none of them is of has one picked`() {
    val unlisted = Instrument.Spot("DOGE", "USDT")
    val asked = config.copy(instruments = listOf(FakeExecutionVenue.ETH_PERP, unlisted))

    val report = assess(FakeExecutionVenue(clock = clock::now), config = asked)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.markets.map { it.instrument })
        .containsExactly(FakeExecutionVenue.ETH_PERP, FakeExecutionVenue.BTC_SPOT)
    assertThat(report.notes)
        .containsExactly("DOGE-USDT-SPOT: not checked, because the venue does not list it")
  }

  @Test
  fun `a check that is not selected is not run`() {
    val report =
        assess(FakeExecutionVenue(clock = clock::now)) { it.scope == VenueCheckScope.FUNDING }

    assertThat(namesOf(report.records))
        .containsExactly("The funding periods of $PERP are listed as declared")
  }

  @Test
  fun `a venue that cannot say what it is has a report and no check`() {
    val venue =
        object : ExecutionVenue by FakeExecutionVenue(clock = clock::now) {
          override val venue: Venue
            get() = throw IllegalStateException("not configured")
        }

    val report = runBlocking { VenueConformance.assess(venue, config = config) }

    assertThat(report.venueId).isEqualTo(VenueConformance.UNDESCRIBED)
    assertThat(report.conforms).isFalse()
    assertThat(report.records).isEmpty()
    assertThat(report.format())
        .contains("[FIXTURE] FAILED   The venue's description: not configured")
  }

  @Test
  fun `an update before a reset fails the stream it is on`() {
    assertThat(failedWith(VenueFault.UPDATES_BEFORE_A_RESET))
        .containsExactly(
            "The order book stream of $SPOT sends a reset, then updates",
            "The order book stream sends a reset for each of 2 markets of spot")
  }

  @Test
  fun `a market that is never reset fails the stream of several markets`() {
    assertThat(failedWith(VenueFault.RESETS_ONLY_THE_FIRST_MARKET))
        .containsExactly("The order book stream sends a reset for each of 2 markets of spot")
  }

  @Test
  fun `a stream that names a market it was not opened on fails`() {
    assertThat(failedWith(VenueFault.STREAMS_A_MARKET_NOT_ASKED_FOR))
        .containsExactly(
            "The order book stream of $SPOT sends a reset, then updates",
            "The order book stream sends a reset for each of 2 markets of spot")
  }

  @Test
  fun `a crossed book fails, read and kept from a stream`() {
    assertThat(failedWith(VenueFault.CROSSES_THE_BOOK))
        .containsExactly("The order book of $SPOT is read in full")
    assertThat(failedWith(VenueFault.CROSSES_THE_STREAMED_BOOK))
        .containsExactly(
            "The order book stream of $SPOT sends a reset, then updates",
            "The order book stream sends a reset for each of 2 markets of spot")
  }

  @Test
  fun `a level beyond the declared depth fails, read and kept from a stream`() {
    assertThat(failedWith(VenueFault.READS_A_LEVEL_BEYOND_DEPTH))
        .containsExactly("The order book of $SPOT is read in full")
    assertThat(failedWith(VenueFault.STREAMS_A_LEVEL_BEYOND_DEPTH))
        .containsExactly(
            "The order book stream of $SPOT sends a reset, then updates",
            "The order book stream sends a reset for each of 2 markets of spot")
  }

  @Test
  fun `an unsupported call that answers fails`() {
    assertThat(failedWith(VenueFault.ANSWERS_AN_UNSUPPORTED_READ))
        .containsExactly("A read that is not supported is refused with NOT_SUPPORTED")
    assertThat(failedWith(VenueFault.ANSWERS_AN_UNSUPPORTED_STREAM))
        .containsExactly("A stream that is not supported is refused with NOT_SUPPORTED")
  }

  @Test
  fun `a required credential that is not enforced fails`() {
    assertThat(failedWith(VenueFault.IGNORES_THAT_A_CREDENTIAL_IS_REQUIRED, required = true))
        .containsExactly(credentialChecks[0])
    assertThat(failedWith(VenueFault.TAKES_ANOTHER_PROVIDERS_CREDENTIAL, required = true))
        .containsExactly(credentialChecks[1])
  }

  @Test
  fun `a market twice on one stream that is taken fails`() {
    assertThat(failedWith(VenueFault.TAKES_A_MARKET_TWICE))
        .containsExactly("A request the order book stream cannot serve is refused")
  }

  @Test
  fun `a listing that contradicts the venue's description fails`() {
    // The listing gives one market the wrong stream group. The suite then expects that market not
    // to share a stream with markets that it does share one with.
    assertThat(failedWith(VenueFault.LISTS_A_MARKET_OF_NO_STREAM_GROUP))
        .containsExactly(
            "The markets are listed, each well formed",
            "A request the best bid and ask stream cannot serve is refused")
    assertThat(failedWith(VenueFault.FINDS_AN_UNKNOWN_MARKET))
        .containsExactly("A market the venue does not list is not found")
  }

  @Test
  fun `a read that is not as its market declares fails`() {
    assertThat(failedWith(VenueFault.READS_TRADES_NEWEST_FIRST))
        .containsExactly("The recent trades of $SPOT are read oldest first, as declared")
    assertThat(failedWith(VenueFault.LISTS_THE_FORMING_CANDLE))
        .containsExactly("The traded candles of $SPOT are listed as declared")
    assertThat(failedWith(VenueFault.NAMES_A_KIND_OF_NO_SETTLEMENT_PRICE))
        .containsExactly("The funding periods of $PERP are listed as declared")
    assertThat(failedWith(VenueFault.READS_A_TOP_UNLIKE_THE_BOOK))
        .containsExactly(
            "The best bid and ask of $SPOT are read, and match its order book if it has one")
  }

  @Test
  fun `every fault a venue can be given is caught`() {
    for (fault in VenueFault.entries) {
      // The trades that the candles are compared with stay among the recent ones only in a quiet
      // market.
      val quiet = fault == VenueFault.MAKES_CANDLES_UNLIKE_THEIR_TRADES
      assertThat(failedWith(fault, required = true, quiet = quiet), name = "$fault").isNotEmpty()
    }
  }
}
