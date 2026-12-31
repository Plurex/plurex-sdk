package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name

/*
 * Checks for a venue that calls an exchange itself. The venue makes them before it reads anything
 * or opens a stream. They check that the venue takes the credential, that the venue and the market
 * support the call, and that one stream can carry the markets named. When a check fails, nothing
 * has been sent to the exchange.
 */

/**
 * Returns the credential to call this venue with. It is null when the venue takes none, even if one
 * was sent, or when a credential is optional and none was sent. Throws with
 * [ErrorCodes.INVALID_CREDENTIAL] when one is required and none was sent, or when [credential]
 * belongs to another provider or is of a kind the venue does not take.
 */
fun Venue.requireCredential(credential: Credential?): Credential? {
  val takes = this.credential ?: return null
  if (credential == null) {
    if (takes.required)
        invalidCredential("The venue $id requires a credential for ${takes.providerId}")
    return null
  }
  if (credential.providerId != takes.providerId ||
      credential.type !in takes.supportedCredentialTypes)
      invalidCredential(
          "The venue $id takes a credential for ${takes.providerId}, of the kinds " +
              takes.supportedCredentialTypes.joinToString())
  return credential
}

/** The reads and streams a market can have. An error uses it to say which one is not supported. */
enum class VenueCall(val described: String, internal val onVenue: (VenueCapabilities) -> Boolean) {
  GET_ORDER_BOOK_L2("reading an order book", { it.supportsGetOrderBookL2 }),
  SUBSCRIBE_TO_ORDER_BOOK_L2S("following an order book", { it.supportsSubscribeToOrderBookL2s }),
  GET_ORDER_BOOK_L1("reading a best bid and ask", { it.supportsGetOrderBookL1 }),
  SUBSCRIBE_TO_ORDER_BOOK_L1S(
      "following a best bid and ask", { it.supportsSubscribeToOrderBookL1s }),
  GET_RECENT_TRADES("reading recent trades", { it.supportsGetRecentTrades }),
  SUBSCRIBE_TO_TRADES("following trades", { it.supportsSubscribeToTrades }),
  GET_PRICE("reading a price", { it.supportsGetPrice }),
  SUBSCRIBE_TO_PRICES("following a price", { it.supportsSubscribeToPrices }),
  GET_MARKET_STATISTICS("reading statistics", { it.supportsGetMarketStatistics }),
  SUBSCRIBE_TO_MARKET_STATISTICS(
      "following statistics", { it.supportsSubscribeToMarketStatistics }),
  GET_INDICATIVE_FUNDING("reading indicative funding", { it.supportsGetIndicativeFunding }),
  SUBSCRIBE_TO_INDICATIVE_FUNDINGS(
      "following indicative funding", { it.supportsSubscribeToIndicativeFundings }),
  GET_OPEN_INTEREST("reading open interest", { it.supportsGetOpenInterest }),
  SUBSCRIBE_TO_OPEN_INTERESTS("following open interest", { it.supportsSubscribeToOpenInterests }),
  LIST_CANDLES("listing candles", { it.supportsListCandles }),
  SUBSCRIBE_TO_CANDLES("following candles", { it.supportsSubscribeToCandles }),
  LIST_FUNDING_PERIODS("listing funding periods", { it.supportsListFundingPeriods }),
}

/**
 * Whether [market] supports [call], according to the market's own data. [kind] is the price kind,
 * for a call for prices or candles. [interval] is the interval, for a call for candles. [before] is
 * for a call that lists candles: true for the candles before a given time, and false for the latest
 * candles.
 */
fun VenueMarket.supports(
    call: VenueCall,
    kind: PriceKind? = null,
    interval: CandleInterval? = null,
    before: Boolean = false,
): Boolean {
  val data = this.data
  return when (call) {
    VenueCall.GET_ORDER_BOOK_L2 -> data.orderBookL2?.getSource != null
    VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S -> data.orderBookL2?.subscribeSource != null
    VenueCall.GET_ORDER_BOOK_L1 -> data.orderBookL1?.getSource != null
    VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S -> data.orderBookL1?.subscribeSource != null
    VenueCall.GET_RECENT_TRADES -> data.trades?.getSource != null
    VenueCall.SUBSCRIBE_TO_TRADES -> data.trades?.subscribeSource != null
    VenueCall.GET_PRICE -> kind != null && data.prices.of(kind)?.getSource != null
    VenueCall.SUBSCRIBE_TO_PRICES -> kind != null && data.prices.of(kind)?.subscribeSource != null
    VenueCall.GET_MARKET_STATISTICS -> data.statistics?.getSource != null
    VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS -> data.statistics?.subscribeSource != null
    VenueCall.GET_INDICATIVE_FUNDING -> data.indicativeFunding?.getSource != null
    VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS -> data.indicativeFunding?.subscribeSource != null
    VenueCall.GET_OPEN_INTEREST -> data.openInterest?.getSource != null
    VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS -> data.openInterest?.subscribeSource != null
    VenueCall.LIST_CANDLES -> {
      val series = kind?.let { data.candles.of(it) }
      val variant = if (before) series?.listByInstrumentBefore else series?.listByInstrument
      variant?.supported == true && interval in series!!.supportedListIntervals
    }
    VenueCall.SUBSCRIBE_TO_CANDLES -> {
      val series = kind?.let { data.candles.of(it) }
      series?.subscribeSource != null && interval in series.supportedSubscribeIntervals
    }
    VenueCall.LIST_FUNDING_PERIODS -> data.fundingPeriods?.listByInstrument?.supported == true
  }
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the venue does not have [call], or when [market] does
 * not have it for the given [kind], [interval] and [before].
 */
fun Venue.requireRead(
    call: VenueCall,
    market: VenueMarket,
    kind: PriceKind? = null,
    interval: CandleInterval? = null,
    before: Boolean = false,
) {
  if (!call.onVenue(capabilities)) notSupported("The venue $id does not support ${call.described}")
  if (!market.supports(call, kind, interval, before))
      notSupported(
          "${market.instrument.name()} on $id does not support ${call.described}" +
              listOfNotNull(kind, interval)
                  .joinToString(prefix = " of ", separator = " ")
                  .takeIf { kind != null || interval != null }
                  .orEmpty())
}

/**
 * Checks the markets named for a stream of [call], and returns them. There must be at least one,
 * each named only once and listed by the venue. All must be from one stream group, and no more than
 * that group's limit, if it has one. Each must have the stream for the given [kind] and [interval].
 * [marketOf] looks up a market in the venue's catalogue, and returns null for an instrument the
 * venue has no market for.
 *
 * Throws with one of these codes:
 * - [ErrorCodes.NOT_SUPPORTED] when the venue does not have the stream, or when the only faults are
 *   markets that do not have it;
 * - [ErrorCodes.NOT_FOUND] when the only faults are markets that the venue does not list, as for a
 *   read of one market;
 * - [ErrorCodes.VALIDATION_FAILED] in every other case.
 *
 * When markets are at fault, the error lists each fault with the path of its instrument in the
 * request. [ExecutionError.instruments] holds the instruments at fault, or all of them when they
 * cannot share one stream.
 */
suspend fun Venue.requireStream(
    call: VenueCall,
    instruments: List<Instrument>,
    kind: PriceKind? = null,
    interval: CandleInterval? = null,
    marketOf: suspend (Instrument) -> VenueMarket?,
): List<VenueMarket> {
  if (!call.onVenue(capabilities)) notSupported("The venue $id does not support ${call.described}")
  if (instruments.isEmpty())
      invalid(listOf(ExecutionError.Issue("instruments", "A stream must name at least one market")))
  val invalid = mutableListOf<ExecutionError.Issue>()
  val unknown = mutableListOf<ExecutionError.Issue>()
  val unsupported = mutableListOf<ExecutionError.Issue>()
  val markets = mutableListOf<VenueMarket>()
  val atFault = mutableListOf<Instrument>()
  val seen = mutableSetOf<Instrument>()
  instruments.forEachIndexed { index, instrument ->
    val path = "instruments[$index]"
    if (!seen.add(instrument)) {
      invalid += ExecutionError.Issue(path, "${instrument.name()} is named more than once")
      atFault += instrument
      return@forEachIndexed
    }
    val market = marketOf(instrument)
    when {
      market == null ->
          unknown += ExecutionError.Issue(path, "The venue $id has no market ${instrument.name()}")
      !market.supports(call, kind, interval) ->
          unsupported +=
              ExecutionError.Issue(
                  path, "${instrument.name()} on $id does not support ${call.described}")
      else -> markets += market
    }
    if (market == null || !market.supports(call, kind, interval)) atFault += instrument
  }
  val groups = markets.map { it.streamGroup }.distinct()
  if (groups.size > 1) {
    invalid +=
        ExecutionError.Issue(
            "instruments",
            "A stream takes markets of only one stream group, but these are in the groups " +
                groups.joinToString())
    atFault += instruments
  }
  val most = streamGroups.firstOrNull { it.id == groups.singleOrNull() }?.maxMarketsPerStream
  if (most != null && instruments.size > most) {
    invalid +=
        ExecutionError.Issue(
            "instruments",
            "A stream on $id takes at most $most ${groups.single()} markets, but " +
                "${instruments.size} were named")
    atFault += instruments
  }
  val faults = invalid + unknown + unsupported
  if (faults.isEmpty()) return markets
  refused(
      when (faults) {
        unknown -> ErrorCodes.NOT_FOUND
        unsupported -> ErrorCodes.NOT_SUPPORTED
        else -> ErrorCodes.VALIDATION_FAILED
      },
      faults,
      atFault.distinct())
}

private fun invalidCredential(message: String): Nothing =
    throw ExecutionHostException(ExecutionError(ErrorCodes.INVALID_CREDENTIAL, message))

private fun notSupported(message: String): Nothing =
    throw ExecutionHostException(ExecutionError(ErrorCodes.NOT_SUPPORTED, message))

private fun invalid(issues: List<ExecutionError.Issue>): Nothing =
    refused(ErrorCodes.VALIDATION_FAILED, issues)

private fun refused(
    code: String,
    issues: List<ExecutionError.Issue>,
    instruments: List<Instrument> = emptyList(),
): Nothing =
    throw ExecutionHostException(
        ExecutionError(
            code,
            issues.joinToString("; ") { it.message },
            issues = issues,
            instruments = instruments))
