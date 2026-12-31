package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.DataSource
import io.plurex.sdk.execution.venue.FundingPeriod
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueMarket
import kotlin.time.Instant

private fun VenueCheckContext.following(market: VenueMarket) =
    Following(market, config, since = config.clock.now())

/**
 * A market's whole order book can be read. Each side is in order of price, the book is not crossed
 * and is no deeper than the market declares, and every level fits the market's increments. If the
 * market is trading, its order book has both sides.
 */
class OrderBookL2ReadCheck(private val market: VenueMarket) :
    VenueCheck(
        "The order book of ${market.instrument.name()} is read in full",
        VenueCheckScope.ORDER_BOOKS) {
  override suspend fun perform(context: VenueCheckContext): String {
    val of = context.following(market)
    val book = context.venue.getOrderBookL2(market.instrument, context.credential)
    val fault =
        bookFault(market, book, market.data.orderBookL2?.getDepth)
            ?: of.timeFault(book.observedAt, book.receivedAt, context.config.clock.now())
    fault?.let { fail("The order book of ${market.instrument.name()}: $it") }
    ensure(!market.trading || (book.bids.isNotEmpty() && book.asks.isNotEmpty())) {
      "${market.instrument.name()} is trading, but its order book has " +
          "${book.bids.size} bids and ${book.asks.size} asks"
    }
    return "${book.bids.size} bids and ${book.asks.size} asks, around " +
        "${book.bids.firstOrNull()?.price} and ${book.asks.firstOrNull()?.price}"
  }
}

/**
 * A market's best bid and ask can be read, and they are not crossed. If the venue also has the
 * order book, they agree with its top, read at about the same time. An emulated best bid and ask is
 * made from that order book.
 */
class OrderBookL1ReadCheck(private val market: VenueMarket) :
    VenueCheck(
        "The best bid and ask of ${market.instrument.name()} are read, and match its order " +
            "book if it has one",
        VenueCheckScope.ORDER_BOOKS) {
  override suspend fun perform(context: VenueCheckContext): String {
    val venue = context.venue
    val of = context.following(market)
    val top = venue.getOrderBookL1(market.instrument, context.credential)
    val fault =
        topFault(market, top)
            ?: of.timeFault(top.observedAt, top.receivedAt, context.config.clock.now())
    fault?.let { fail("The best bid and ask of ${market.instrument.name()}: $it") }
    val emulated = market.data.orderBookL1?.getSource == DataSource.EMULATED
    val beside =
        if (context.described.offers(market, VenueCall.GET_ORDER_BOOK_L2)) {
          context.agree("The best bid and ask as read, and the top of the order book as read") {
            val read = venue.getOrderBookL1(market.instrument, context.credential)
            val book = venue.getOrderBookL2(market.instrument, context.credential)
            topsApart(read.top(), book.top(), context.config.tolerance)
          }
          if (emulated) ", as the top of the order book it is made from"
          else ", as the top of the order book"
        } else ""
    return "${top.bid?.price} and ${top.ask?.price}$beside"
  }
}

/**
 * A market's recent trades are read oldest first, and each price is a multiple of the market's
 * price increment. A trade has the taker's side and an ID exactly when the market declares them.
 */
class RecentTradesReadCheck(private val market: VenueMarket) :
    VenueCheck(
        "The recent trades of ${market.instrument.name()} are read oldest first, as declared",
        VenueCheckScope.TRADES) {
  override suspend fun perform(context: VenueCheckContext): String {
    val of = context.following(market)
    val trades = context.venue.getRecentTrades(market.instrument, context.credential)
    val now = context.config.clock.now()
    val fault =
        tradesFault(market, trades, now, context.config.clockSkew)
            ?: trades.firstNotNullOfOrNull { of.timeFault(it.observedAt, it.receivedAt, now) }
    fault?.let { fail("The recent trades of ${market.instrument.name()}: $it") }
    return if (trades.isEmpty())
        "no trades, so there is nothing to check against what the market declares"
    else "${trades.size} trades, the last at ${trades.last().price}"
  }
}

/** A market's price of one kind is returned as that kind of price. */
class PriceReadCheck(private val market: VenueMarket, private val kind: PriceKind) :
    VenueCheck(
        "The ${kind.name.lowercase()} price of ${market.instrument.name()} is reported " +
            "as that kind of price",
        VenueCheckScope.OBSERVATIONS) {
  override val id: String
    get() = "price-read-${kind.name.lowercase()}"

  override suspend fun perform(context: VenueCheckContext): String {
    val of = context.following(market)
    val price = context.venue.getPrice(market.instrument, kind, context.credential)
    priceFault(of, kind, price, context.config.clock.now())?.let {
      fail("The $kind price of ${market.instrument.name()}: $it")
    }
    return price.price?.toPlainString() ?: "no price now"
  }
}

/**
 * A market's statistics cover the window the market declares, and have no field the market does not
 * declare.
 */
class MarketStatisticsReadCheck(private val market: VenueMarket) :
    VenueCheck(
        "The statistics of ${market.instrument.name()} are read as declared",
        VenueCheckScope.OBSERVATIONS) {
  override suspend fun perform(context: VenueCheckContext): String {
    val of = context.following(market)
    val statistics = context.venue.getMarketStatistics(market.instrument, context.credential)
    statisticsFault(of, statistics, context.config.clock.now())?.let {
      fail("The statistics of ${market.instrument.name()}: $it")
    }
    val declared = market.data.statistics?.supportedFields.orEmpty()
    val absent = declared.filter { statistics.field(it) == null }
    return "over ${statistics.window}, ${declared.size - absent.size} of ${declared.size} fields" +
        if (absent.isEmpty()) "" else "; $absent are declared but absent now"
  }
}

/**
 * A perpetual's indicative funding rate is within the cap and floor that its market declares, and
 * its funding time has not passed.
 */
class IndicativeFundingReadCheck(private val market: VenueMarket) :
    VenueCheck(
        "The indicative funding of ${market.instrument.name()} is read and is well formed",
        VenueCheckScope.OBSERVATIONS) {
  override suspend fun perform(context: VenueCheckContext): String {
    val of = context.following(market)
    val funding = context.venue.getIndicativeFunding(market.instrument, context.credential)
    fundingFault(of, funding, context.config.clock.now())?.let {
      fail("The indicative funding of ${market.instrument.name()}: $it")
    }
    return "${funding.rate?.toPlainString() ?: "no rate now"}, next at ${funding.nextFundingTime}"
  }
}

/** A market's open interest is in the unit the market declares. */
class OpenInterestReadCheck(private val market: VenueMarket) :
    VenueCheck(
        "The open interest of ${market.instrument.name()} is read in its declared unit",
        VenueCheckScope.OBSERVATIONS) {
  override suspend fun perform(context: VenueCheckContext): String {
    val of = context.following(market)
    val interest = context.venue.getOpenInterest(market.instrument, context.credential)
    openInterestFault(of, interest, context.config.clock.now())?.let {
      fail("The open interest of ${market.instrument.name()}: $it")
    }
    return "${interest.amount?.toPlainString() ?: "no amount now"} ${interest.unit}"
  }
}

/** The shortest, a middle and the longest of [intervals], which is enough of a sample to check. */
private fun sampled(intervals: List<CandleInterval>): List<CandleInterval> =
    intervals.sorted().let { listOf(it.first(), it[it.size / 2], it.last()).distinct() }

/**
 * A market's candles of one price kind are listed as declared. The check reads two pages at the
 * shortest, a middle and the longest interval that the market supports. Each candle starts on a
 * boundary of its interval and lasts for one interval. The candles are in the order the market
 * declares, and none is listed twice, on one page or across both. The candle now forming is not
 * listed.
 */
class CandlesListingCheck(private val market: VenueMarket, private val kind: PriceKind) :
    VenueCheck(
        "The ${kind.name.lowercase()} candles of ${market.instrument.name()} are " +
            "listed as declared",
        VenueCheckScope.CANDLES) {
  override val id: String
    get() = "candles-listing-${kind.name.lowercase()}"

  override suspend fun perform(context: VenueCheckContext): String {
    val series = market.data.candles.of(kind)!!
    val ordering = series.listByInstrument.defaultOrdering
    val query = CandlesQuery.ByInstrument(market.instrument)
    val found =
        sampled(series.supportedListIntervals).map { interval ->
          val what = "The $interval $kind candles of ${market.instrument.name()}"
          var pages = 0
          val candles =
              everyPage(what, context.config.mostPages, enough = { ++pages >= 2 }) { cursor ->
                context.venue.listCandles(query, kind, interval, cursor, context.credential)
              }
          val now = context.config.clock.now()
          val fault =
              candlesFault(market, candles, kind, interval, ordering)
                  ?: candles
                      .firstOrNull { it.endAt > now + context.config.clockSkew }
                      ?.let {
                        "the candle that ends at ${it.endAt} is listed, but it has not ended"
                      }
          fault?.let { fail("$what: $it") }
          ensure(candles.isNotEmpty() || !market.trading) {
            "$what: none is listed, but the market is trading"
          }
          "${candles.size} candles of $interval"
        }
    return found.joinToString()
  }
}

/**
 * A listing of candles before a given time contains only candles that had ended by then. The check
 * tries the present time, the start of the oldest candle in that answer, and a time before any
 * market traded, which must return none.
 */
class CandlesBeforeListingCheck(private val market: VenueMarket, private val kind: PriceKind) :
    VenueCheck(
        "The ${kind.name.lowercase()} candles of ${market.instrument.name()} are " +
            "listed before a given time",
        VenueCheckScope.CANDLES) {
  override val id: String
    get() = "candles-before-listing-${kind.name.lowercase()}"

  override suspend fun perform(context: VenueCheckContext): String {
    val series = market.data.candles.of(kind)!!
    val ordering = series.listByInstrumentBefore.defaultOrdering
    val interval = series.supportedListIntervals.min()
    val what = "The $interval $kind candles of ${market.instrument.name()}"
    suspend fun before(time: Instant): List<Candle> {
      val candles =
          context.venue
              .listCandles(
                  CandlesQuery.ByInstrumentBefore(market.instrument, time),
                  kind,
                  interval,
                  credential = context.credential)
              .items
      val fault =
          candlesFault(market, candles, kind, interval, ordering)
              ?: candles
                  .firstOrNull { it.endAt > time }
                  ?.let { "the candle that ends at ${it.endAt} is listed, but it had not ended" }
      fault?.let { fail("$what before $time: $it") }
      return candles
    }
    val first = before(context.config.clock.now())
    ensure(first.isNotEmpty() || !market.trading) {
      "$what: none is listed before now, but the market is trading"
    }
    val second = first.minOfOrNull { it.startAt }?.let { before(it) }.orEmpty()
    val ancient = before(DISTANT_PAST)
    ensure(ancient.isEmpty()) { "$what: ${ancient.size} are listed before $DISTANT_PAST" }
    return "${first.size} before now, ${second.size} before those, none before $DISTANT_PAST"
  }

  private companion object {
    /** A time before any market in the suite had traded. */
    val DISTANT_PAST = Instant.parse("2005-01-01T00:00:00Z")
  }
}

/**
 * A perpetual's past funding rates are listed in the order the market declares. The check reads two
 * pages. Each funding time has passed and none is listed twice. A period that names the kind of its
 * settlement price also has the price.
 */
class FundingPeriodsListingCheck(private val market: VenueMarket) :
    VenueCheck(
        "The funding periods of ${market.instrument.name()} are listed as declared",
        VenueCheckScope.FUNDING) {
  override suspend fun perform(context: VenueCheckContext): String {
    val ordering = market.data.fundingPeriods?.listByInstrument?.defaultOrdering
    val what = "The funding periods of ${market.instrument.name()}"
    var pages = 0
    val periods =
        everyPage(what, context.config.mostPages, enough = { ++pages >= 2 }) { cursor ->
          context.venue.listFundingPeriods(market.instrument, cursor, context.credential)
        }
    fault(periods, ordering, context.config.clock.now() + context.config.clockSkew)?.let {
      fail("$what: $it")
    }
    return "${periods.size} periods over $pages pages" +
        if (periods.isEmpty()) ", so there is nothing to check against the declared order" else ""
  }

  private fun fault(
      periods: List<FundingPeriod>,
      ordering: CursorResultOrdering?,
      now: Instant,
  ): String? {
    val times = periods.map { it.fundingTime }
    val ascending = times.zipWithNext().all { (a, b) -> a < b }
    val descending = times.zipWithNext().all { (a, b) -> a > b }
    return when {
      times.toSet().size != times.size -> "one funding time is listed twice"
      ordering == CursorResultOrdering.CHRONOLOGICAL && !ascending ->
          "they are not ordered oldest first"
      ordering == CursorResultOrdering.REVERSE_CHRONOLOGICAL && !descending ->
          "they are not ordered newest first"
      !ascending && !descending -> "they are in neither oldest-first nor newest-first order"
      times.any { it > now } -> "a funding that has not yet fallen due is listed, at ${times.max()}"
      periods.any { it.interval?.isPositive() == false } -> "a period's length is not above zero"
      periods.any { period -> period.settlementPrice?.let { it.signum() <= 0 } == true } ->
          "a settlement price is not above zero"
      periods.any { it.settlementPrice == null && it.settlementPriceKind != null } ->
          "a period says which kind of price it was settled at, and has no settlement price"
      else -> null
    }
  }
}

/**
 * A read that the venue or a market does not support is refused with NOT_SUPPORTED. Each read is
 * tried on a market that does not support it. The check prefers one of the markets the run checks
 * in, and otherwise uses any market the venue lists. It also tries each kind of price, and candles
 * by kind, by interval and before a time, on a market that does not support them.
 */
class UnsupportedVenueReadsCheck :
    VenueCheck(
        "A read that is not supported is refused with NOT_SUPPORTED", VenueCheckScope.DESCRIPTION) {
  override suspend fun perform(context: VenueCheckContext): String {
    val venue = context.venue
    val described = context.described
    val credential = context.credential
    val markets = context.markets + context.catalogue
    if (markets.isEmpty())
        skip(SkipClass.NOTHING_TO_CHECK, "The venue lists no market to make the read on")
    val reads = mutableListOf<Pair<String, suspend () -> Any?>>()
    fun lacking(
        call: VenueCall,
        kind: PriceKind? = null,
        interval: CandleInterval? = null,
        before: Boolean = false,
        from: List<VenueMarket> = markets,
        read: suspend (VenueMarket) -> Any?,
    ) {
      val market =
          from.firstOrNull { !described.offers(it, call, kind, interval, before) } ?: return
      val terms = listOfNotNull(kind, interval, "before a time".takeIf { before })
      val what =
          call.described +
              if (terms.isEmpty()) "" else terms.joinToString(" ", prefix = " (", postfix = ")")
      reads += "$what of ${market.instrument.name()}" to { read(market) }
    }
    lacking(VenueCall.GET_ORDER_BOOK_L2) { venue.getOrderBookL2(it.instrument, credential) }
    lacking(VenueCall.GET_ORDER_BOOK_L1) { venue.getOrderBookL1(it.instrument, credential) }
    lacking(VenueCall.GET_RECENT_TRADES) { venue.getRecentTrades(it.instrument, credential) }
    for (kind in PriceKind.entries) {
      lacking(VenueCall.GET_PRICE, kind) { venue.getPrice(it.instrument, kind, credential) }
    }
    lacking(VenueCall.GET_MARKET_STATISTICS) {
      venue.getMarketStatistics(it.instrument, credential)
    }
    lacking(VenueCall.GET_INDICATIVE_FUNDING) {
      venue.getIndicativeFunding(it.instrument, credential)
    }
    lacking(VenueCall.GET_OPEN_INTEREST) { venue.getOpenInterest(it.instrument, credential) }
    lacking(VenueCall.LIST_FUNDING_PERIODS) {
      venue.listFundingPeriods(it.instrument, credential = credential)
    }
    val time = context.config.clock.now()
    for (kind in PriceKind.entries) {
      for (before in listOf(false, true)) {
        fun query(market: VenueMarket) =
            if (before) CandlesQuery.ByInstrumentBefore(market.instrument, time)
            else CandlesQuery.ByInstrument(market.instrument)
        val minute = CandleInterval.MINUTE_1
        lacking(VenueCall.LIST_CANDLES, kind, minute, before) {
          venue.listCandles(query(it), kind, minute, credential = credential)
        }
        // An interval that this market does not support, although it lists candles of this kind.
        for (market in context.markets) {
          val series = market.data.candles.of(kind) ?: continue
          val untaken = (CandleInterval.entries - series.supportedListIntervals.toSet())
          val interval = untaken.firstOrNull { it != minute } ?: continue
          lacking(VenueCall.LIST_CANDLES, kind, interval, before, from = listOf(market)) {
            venue.listCandles(query(it), kind, interval, credential = credential)
          }
        }
      }
    }
    if (reads.isEmpty()) skip(SkipClass.NOTHING_TO_CHECK, "Every market supports every read")
    for ((what, read) in reads.distinctBy { it.first }) {
      refused(ErrorCodes.NOT_SUPPORTED, what.replaceFirstChar { it.uppercase() }, read)
    }
    return "${reads.distinctBy { it.first }.size} unsupported reads refused"
  }
}
