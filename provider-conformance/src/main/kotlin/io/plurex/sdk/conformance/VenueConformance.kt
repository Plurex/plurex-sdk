package io.plurex.sdk.conformance

import io.plurex.sdk.conformance.checks.*
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueMarket
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

/**
 * What a run against a venue found. A venue conforms when no check [failed] and the run had what it
 * needed to start: the venue's description, a credential where one is required, and markets to
 * check in.
 */
data class VenueConformanceReport(
    val venueId: String,
    val records: List<VenueCheckRecord>,
    /** What the run needed before its first check and could not get. */
    val fixtures: List<FixtureRecord> = emptyList(),
    /** The markets the checks read and followed. */
    val markets: List<VenueMarket> = emptyList(),
    /**
     * Findings of the run that belong to no check, such as a market the run was asked to check but
     * the venue does not list.
     */
    val notes: List<String> = emptyList(),
) {
  val failed: List<VenueCheckRecord>
    get() = records.filter { it.failed }

  val skipped: List<VenueCheckRecord>
    get() = records.filter { it.result is CheckResult.Skipped }

  val conforms: Boolean
    get() = failed.isEmpty() && fixtures.none { it.failed }

  fun format(): String = buildString {
    val passed = records.count { it.passed }
    appendLine("$venueId: $passed passed, ${failed.size} failed, ${skipped.size} skipped")
    appendLine("markets: ${markets.joinToString { it.instrument.name() }.ifEmpty { "none" }}")
    notes.forEach { appendLine("note: $it") }
    for (fixture in fixtures) {
      val line =
          if (fixture.failed) "FAILED   ${fixture.name}: ${fixture.outcome}"
          else "passed   ${fixture.name}: ${fixture.outcome}"
      appendLine("[FIXTURE] $line")
    }
    for (record in records) {
      val line =
          when (val result = record.result) {
            is CheckResult.Passed -> "passed   ${record.check.name}: ${result.message}"
            is CheckResult.Failed -> "FAILED   ${record.check.name}: ${result.message}"
            is CheckResult.Skipped -> "skipped  ${record.check.name}: ${result.reason}"
          }
      appendLine("[${record.check.scope}] $line")
    }
  }
}

object VenueConformance {
  /** The name a report gives a venue whose description could not be read. */
  const val UNDESCRIBED = "undescribed-venue"

  /**
   * Runs every check against [venue], one after another, and reports what each found. Every check
   * only reads: no order is placed, nothing is changed anywhere, and no account is needed.
   *
   * [credential] is passed to a venue that takes one; a venue that requires one is not run without
   * it. The run reads every market the venue lists, picks one market of each kind of instrument to
   * check in, and plans its checks from what the venue and those markets declare: what is declared
   * is read and followed, and what is not declared must be refused. [select] leaves a check out of
   * the run.
   */
  suspend fun assess(
      venue: ExecutionVenue,
      credential: Credential? = null,
      config: VenueConformanceConfig = VenueConformanceConfig(),
      select: (VenueCheck) -> Boolean = { true },
  ): VenueConformanceReport {
    // A venue that cannot say what it is has a report like any other, and no check is run.
    val described =
        try {
          venue.venue
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          val failed = FixtureRecord("The venue's description", "${e.message}", e)
          return VenueConformanceReport(UNDESCRIBED, emptyList(), listOf(failed))
        }
    val taken = described.credential
    if (taken?.required == true && credential == null) {
      val outcome =
          "${described.id} requires a credential for ${taken.providerId}, and none was given"
      val failed =
          FixtureRecord("The venue's credential", outcome, IllegalArgumentException(outcome))
      return VenueConformanceReport(described.id, emptyList(), listOf(failed))
    }
    val selection =
        try {
          venue.refreshMarkets(Duration.INFINITE)
          VenueMarketSelector.select(venue, config)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          val failed = FixtureRecord("The markets the checks run in", "${e.message}", e)
          return VenueConformanceReport(described.id, emptyList(), listOf(failed))
        }
    val context =
        VenueCheckContext(venue, credential, config, selection.markets, selection.catalogue)
    val records = mutableListOf<VenueCheckRecord>()
    for (check in
        checks(described, selection.markets, selection.catalogue, config).filter(select)) {
      if (records.isNotEmpty()) delay(config.pause)
      records += VenueCheckRecord(check, guarded { check.run(context) })
    }
    return VenueConformanceReport(
        described.id, records, markets = selection.markets, notes = selection.notes)
  }

  /**
   * The checks, in the order they run: of [venue] as it describes itself, of each of [markets] (the
   * markets to check in), and of what [catalogue] (every market the venue lists) has beside them.
   */
  fun checks(
      venue: Venue,
      markets: List<VenueMarket>,
      catalogue: List<VenueMarket> = markets,
      config: VenueConformanceConfig = VenueConformanceConfig(),
  ): List<VenueCheck> = buildList {
    add(VenueDescriptionCheck())
    add(VenueMarketsListingCheck())
    add(VenueCapabilitiesCheck())
    add(VenueMarketsReadBackCheck())
    add(UnknownVenueMarketCheck())

    for (market in markets) {
      fun has(call: VenueCall, kind: PriceKind? = null) = venue.offers(market, call, kind)
      if (has(VenueCall.GET_ORDER_BOOK_L2)) add(OrderBookL2ReadCheck(market).of(market))
      if (has(VenueCall.GET_ORDER_BOOK_L1)) add(OrderBookL1ReadCheck(market).of(market))
      if (has(VenueCall.GET_RECENT_TRADES)) add(RecentTradesReadCheck(market).of(market))
      for (kind in PriceKind.entries) {
        if (has(VenueCall.GET_PRICE, kind)) add(PriceReadCheck(market, kind).of(market))
      }
      if (has(VenueCall.GET_MARKET_STATISTICS)) add(MarketStatisticsReadCheck(market).of(market))
      if (has(VenueCall.GET_INDICATIVE_FUNDING)) add(IndicativeFundingReadCheck(market).of(market))
      if (has(VenueCall.GET_OPEN_INTEREST)) add(OpenInterestReadCheck(market).of(market))
      if (venue.capabilities.has(VenueCall.LIST_CANDLES)) {
        for (kind in PriceKind.entries) {
          val series = market.data.candles.of(kind) ?: continue
          if (series.supportedListIntervals.isEmpty()) continue
          if (series.listByInstrument.supported) add(CandlesListingCheck(market, kind).of(market))
          if (series.listByInstrumentBefore.supported)
              add(CandlesBeforeListingCheck(market, kind).of(market))
        }
      }
      if (has(VenueCall.LIST_FUNDING_PERIODS)) add(FundingPeriodsListingCheck(market).of(market))
    }
    add(UnsupportedVenueReadsCheck())

    val kinds = markets.flatMap { market -> streamKindsOf(venue, market).map { it to market } }
    for ((kind, market) in kinds) add(VenueStreamCheck(kind, market).of(market))
    // Several markets on one stream, once for each kind of stream in each stream group.
    for ((kind, market) in kinds.distinctBy { (kind, market) -> kind.name to market.streamGroup }) {
      val most = venue.streamGroups.find { it.id == market.streamGroup }?.maxMarketsPerStream
      val count = minOf(config.streamMarkets, most ?: Int.MAX_VALUE)
      val mates = streamMates(kind, market, venue, catalogue).take(count - 1)
      if (mates.isNotEmpty()) add(VenueStreamOfSeveralCheck(kind, listOf(market) + mates))
    }
    for ((kind, market) in kinds.distinctBy { (kind, _) -> kind.name }) {
      add(VenueStreamRequestCheck(kind, market))
    }
    add(UnsupportedVenueStreamsCheck())

    add(RequiredVenueCredentialCheck())
    add(WrongVenueCredentialCheck())
    add(UnrequiredVenueCredentialCheck())
  }

  /** Says which market a check that is made once for each market is of. */
  private fun VenueCheck.of(market: VenueMarket): VenueCheck = apply {
    instrument = market.instrument
  }

  /** A check that throws what it should not is a failed check, not a failed run. */
  private suspend fun guarded(run: suspend () -> CheckResult): CheckResult {
    val started = TimeSource.Monotonic.markNow()
    return try {
      run()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      CheckResult.Failed(
          "The check threw ${e::class.simpleName} after ${started.elapsedNow()}: ${e.message}", e)
    }
  }
}
