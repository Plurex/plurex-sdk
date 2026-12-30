package io.plurex.sdk.conformance

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.StatisticsField
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.execution.venue.supports
import java.math.BigDecimal
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull

/** Whether the venue says it has [call]. */
internal fun VenueCapabilities.has(call: VenueCall): Boolean =
    when (call) {
      VenueCall.GET_ORDER_BOOK_L2 -> supportsGetOrderBookL2
      VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S -> supportsSubscribeToOrderBookL2s
      VenueCall.GET_ORDER_BOOK_L1 -> supportsGetOrderBookL1
      VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S -> supportsSubscribeToOrderBookL1s
      VenueCall.GET_RECENT_TRADES -> supportsGetRecentTrades
      VenueCall.SUBSCRIBE_TO_TRADES -> supportsSubscribeToTrades
      VenueCall.GET_PRICE -> supportsGetPrice
      VenueCall.SUBSCRIBE_TO_PRICES -> supportsSubscribeToPrices
      VenueCall.GET_MARKET_STATISTICS -> supportsGetMarketStatistics
      VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS -> supportsSubscribeToMarketStatistics
      VenueCall.GET_INDICATIVE_FUNDING -> supportsGetIndicativeFunding
      VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS -> supportsSubscribeToIndicativeFundings
      VenueCall.GET_OPEN_INTEREST -> supportsGetOpenInterest
      VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS -> supportsSubscribeToOpenInterests
      VenueCall.LIST_CANDLES -> supportsListCandles
      VenueCall.SUBSCRIBE_TO_CANDLES -> supportsSubscribeToCandles
      VenueCall.LIST_FUNDING_PERIODS -> supportsListFundingPeriods
    }

/** Whether the market has [call] on any terms: of any price kind, and any variant of a listing. */
internal fun VenueMarket.has(call: VenueCall): Boolean =
    when (call) {
      VenueCall.GET_PRICE,
      VenueCall.SUBSCRIBE_TO_PRICES -> PriceKind.entries.any { supports(call, it) }
      VenueCall.LIST_CANDLES ->
          PriceKind.entries.any { kind ->
            data.candles.of(kind)?.let {
              it.listByInstrument.supported || it.listByInstrumentBefore.supported
            } == true
          }
      VenueCall.SUBSCRIBE_TO_CANDLES ->
          PriceKind.entries.any { data.candles.of(it)?.subscribeSource != null }
      else -> supports(call)
    }

/** Whether a call of [market] on the terms asked is one the venue and the market both have. */
internal fun Venue.offers(
    market: VenueMarket,
    call: VenueCall,
    kind: PriceKind? = null,
    interval: CandleInterval? = null,
    before: Boolean = false,
): Boolean = capabilities.has(call) && market.supports(call, kind, interval, before)

internal val VenueMarket.trading: Boolean
  get() = status == VenueMarketStatus.Trading

internal val VenueMarket.perpetual: Boolean
  get() = instrument.type == InstrumentType.PERP || instrument.type == InstrumentType.PERP_INV

/** An instrument of a kind the venue lists that no venue lists a market of. */
internal fun Venue.unknownInstrument(): Instrument =
    when {
      InstrumentType.PERP in supportedInstrumentTypes &&
          InstrumentType.SPOT !in supportedInstrumentTypes ->
          Instrument.Perp("NONEXISTENT", "UNKNOWN")
      InstrumentType.PERP_INV in supportedInstrumentTypes &&
          InstrumentType.SPOT !in supportedInstrumentTypes ->
          Instrument.PerpInv("NONEXISTENT", "UNKNOWN")
      else -> Instrument.Spot("NONEXISTENT", "UNKNOWN")
    }

/** A credential that names a provider no venue is of, as a key the venue under test cannot take. */
internal fun Venue.credentialOfAnother(): Credential =
    Credential.ApiKey("not-${credential?.providerId ?: id}", "conformance", "conformance")

/**
 * Every item of a paged listing of a venue, following the cursor to its end. Fails when a cursor is
 * given twice, or when the listing has not ended within [mostPages].
 */
internal suspend fun <T> everyPage(
    what: String,
    mostPages: Int,
    enough: (List<T>) -> Boolean = { false },
    page: suspend (cursor: String?) -> Page<T>,
): List<T> {
  val items = mutableListOf<T>()
  val seen = mutableSetOf<String>()
  var cursor: String? = null
  repeat(mostPages) {
    val next = page(cursor)
    items += next.items
    if (enough(items)) return items
    cursor = next.nextCursor ?: return items
    ensure(seen.add(cursor)) { "$what returned the cursor '$cursor' twice" }
  }
  fail("$what returned a cursor on each of $mostPages pages and never reached the end")
}

internal suspend fun ExecutionVenue.everyMarket(mostPages: Int): List<VenueMarket> =
    everyPage("The market listing of ${venue.id}", mostPages) { listMarkets(cursor = it) }

/**
 * Holds [call] to being refused with [code], and returns the error it was refused with. What is
 * asserted is the code and never the message, which is for a person and can change.
 */
internal suspend fun refused(code: String, what: String, call: suspend () -> Any?): ExecutionError {
  val answer =
      try {
        call()
      } catch (e: ExecutionHostException) {
        ensure(e.error.code == code) {
          "$what: expected $code, but the venue answered ${e.error.inFull()}"
        }
        return e.error
      }
  fail("$what: expected $code, but the venue answered with ${brief(answer)}")
}

/**
 * Holds [call] to being refused with VALIDATION_FAILED and to naming what is wrong, and returns the
 * error it was refused with.
 */
internal suspend fun refusedWithIssues(
    code: String,
    what: String,
    named: Boolean,
    call: suspend () -> Any?,
): ExecutionError {
  val error = refused(code, what, call)
  ensure(error.issues.isNotEmpty()) { "$what: the venue refused it as $code but named no issue" }
  ensure(!named || error.issues.any { !it.path.isNullOrBlank() }) {
    "$what: the fault is in one market of the request, but no issue names the path of " +
        "that market: ${error.issues}"
  }
  return error
}

/**
 * What a stream that should not open does: it is refused when it is asked for, or it fails as it is
 * followed, and either is thrown here. One that opens is answered with what it did.
 */
internal suspend fun <T> VenueCheckContext.outcomeOf(open: () -> Flow<T>): String {
  val first = withTimeoutOrNull(config.patience) { listOf(open().firstOrNull()) }
  return when {
    first == null -> "a stream that was still open after ${config.patience} and had sent nothing"
    first.single() == null -> "a stream that ended without an error"
    else -> "a stream that sent ${brief(first.single())}"
  }
}

/** An answer in a report, cut to a length a person reads. */
internal fun brief(answer: Any?): String =
    answer.toString().let { if (it.length > 200) it.take(200) + "..." else it }

/**
 * Looks at one moving market twice, by [differs], until the two looks agree or three tries are
 * spent. Fails with what the last try found.
 */
internal suspend fun VenueCheckContext.agree(what: String, differs: suspend () -> String?) {
  var last: String? = null
  repeat(3) { attempt ->
    if (attempt > 0) delay(pollInterval(config.patience))
    last = differs() ?: return
  }
  fail("$what: $last")
}

/** Whether two prices of one moving market are within [tolerance] of each other, as a fraction. */
internal fun near(one: BigDecimal, other: BigDecimal, tolerance: BigDecimal): Boolean =
    (one - other).abs() <= one.abs().max(other.abs()).multiply(tolerance)

/** What sets the tops of two books of one market apart by more than [tolerance], or null. */
internal fun topsApart(
    one: Pair<BigDecimal?, BigDecimal?>,
    other: Pair<BigDecimal?, BigDecimal?>,
    tolerance: BigDecimal,
): String? {
  fun apart(side: String, a: BigDecimal?, b: BigDecimal?): String? =
      when {
        a == null && b == null -> null
        a == null || b == null -> "the best $side is $a in the first and $b in the second"
        !near(a, b, tolerance) -> "the best $side is $a in the first and $b in the second"
        else -> null
      }
  return apart("bid", one.first, other.first) ?: apart("ask", one.second, other.second)
}

internal fun OrderBookL2.top(): Pair<BigDecimal?, BigDecimal?> =
    bids.firstOrNull()?.price to asks.firstOrNull()?.price

internal fun OrderBookL1.top(): Pair<BigDecimal?, BigDecimal?> = bid?.price to ask?.price

private fun onGrid(value: BigDecimal, increment: BigDecimal): Boolean =
    increment.signum() <= 0 || value.remainder(increment).signum() == 0

/** What is wrong with a level of [market]'s book, or null. A size of zero is an update's alone. */
internal fun levelFault(market: VenueMarket, level: OrderBookLevel, inUpdate: Boolean): String? =
    when {
      level.price.signum() <= 0 -> "a level has a price of ${level.price}, which is not above zero"
      level.size.signum() < 0 || (!inUpdate && level.size.signum() == 0) ->
          "the level at ${level.price} has a size of ${level.size}, which is " +
              (if (inUpdate) "below zero" else "not above zero")
      !onGrid(level.price, market.increments.price) ->
          "the price ${level.price} is not a multiple of the price increment " +
              "${market.increments.price}"
      !onGrid(level.size, market.increments.size) ->
          "the size ${level.size} at ${level.price} is not a multiple of the size " +
              "increment ${market.increments.size}"
      else -> null
    }

/**
 * What is wrong with a whole book of [market], read or in a reset, or null: its levels, their
 * order, that it is not crossed, and that neither side is deeper than [depth].
 */
internal fun bookFault(market: VenueMarket, book: OrderBookL2, depth: Int?): String? =
    (book.bids + book.asks).firstNotNullOfOrNull { levelFault(market, it, inUpdate = false) }
        ?: when {
          book.bids.zipWithNext().any { (a, b) -> a.price <= b.price } ->
              "the bids are not sorted from the highest price to the lowest"
          book.asks.zipWithNext().any { (a, b) -> a.price >= b.price } ->
              "the asks are not sorted from the lowest price to the highest"
          book.bids.isNotEmpty() &&
              book.asks.isNotEmpty() &&
              book.bids.first().price >= book.asks.first().price ->
              "the order book is crossed: the best bid ${book.bids.first().price} is " +
                  "not below the best ask ${book.asks.first().price}"
          depth != null && (book.bids.size > depth || book.asks.size > depth) ->
              "${book.bids.size} bids and ${book.asks.size} asks, but the declared depth is $depth"
          else -> null
        }

/** What is wrong with a best bid and ask of [market], or null. */
internal fun topFault(market: VenueMarket, book: OrderBookL1): String? {
  val bid = book.bid
  val ask = book.ask
  return listOfNotNull(bid, ask).firstNotNullOfOrNull { levelFault(market, it, inUpdate = false) }
      ?: if (bid != null && ask != null && bid.price >= ask.price)
          "the best bid and ask are crossed: the best bid ${bid.price} is not below " +
              "the best ask ${ask.price}"
      else null
}

/**
 * What is wrong with the times of a value, or null: the venue's own is not after now, and the
 * plugin's is not after now nor before [since], when what gave the value was asked for.
 */
internal fun timeFault(
    observedAt: Instant?,
    receivedAt: Instant,
    now: Instant,
    since: Instant,
    skew: Duration,
): String? =
    when {
      observedAt != null && observedAt > now + skew ->
          "observed at $observedAt, which is after the current time, $now"
      receivedAt > now + skew -> "received at $receivedAt, which is after the current time, $now"
      receivedAt < since - skew ->
          "received at $receivedAt, which is before the time it was asked for, $since"
      else -> null
    }

/**
 * What is wrong with trades of [market], or null: each is a trade, they are oldest first, and each
 * says which side took, and has an ID of its own, exactly where the market declares it.
 */
internal fun tradesFault(market: VenueMarket, trades: List<Trade>, now: Instant, skew: Duration) =
    market.data.trades.let { spec ->
      val ids = trades.mapNotNull { it.id }
      when {
        trades.any { it.price.signum() <= 0 || it.size.signum() <= 0 } ->
            "a trade has a price or a size that is not above zero"
        trades.any { !onGrid(it.price, market.increments.price) } ->
            "a trade's price is not a multiple of the price increment ${market.increments.price}"
        trades.zipWithNext().any { (a, b) -> a.observedAt > b.observedAt } ->
            "the trades are not ordered oldest first"
        trades.any { it.observedAt > now + skew } -> "a trade happened after the current time, $now"
        spec?.supportsTakerSide == true && trades.any { it.takerSide == null } ->
            "a trade does not say which side was the taker, but the market declares that trades do"
        spec?.supportsTakerSide != true && trades.any { it.takerSide != null } ->
            "a trade says which side was the taker, but the market does not declare that trades do"
        spec?.supportsTradeId == true && trades.any { it.id.isNullOrBlank() } ->
            "a trade has no ID, but the market declares that trades have IDs"
        spec?.supportsTradeId != true && ids.isNotEmpty() ->
            "a trade has an ID, but the market does not declare that trades have IDs"
        ids.toSet().size != ids.size -> "two trades have the same ID"
        else -> null
      }
    }

internal fun MarketStatistics.field(field: StatisticsField): BigDecimal? =
    when (field) {
      StatisticsField.OPEN -> open
      StatisticsField.HIGH -> high
      StatisticsField.LOW -> low
      StatisticsField.PREVIOUS_CLOSE -> previousClose
      StatisticsField.VOLUME_BASE -> volumeBase
      StatisticsField.VOLUME_QUOTE -> volumeQuote
    }

/** Whether [candle] starts on a boundary of [interval], counted from the epoch, and spans it. */
private fun aligned(candle: Candle, interval: CandleInterval): Boolean =
    candle.endAt - candle.startAt == interval.length &&
        Math.floorMod(candle.startAt.epochSeconds, interval.length.inWholeSeconds) == 0L &&
        candle.startAt.nanosecondsOfSecond == 0

/**
 * What is wrong with candles of [market], of one price kind and [interval], or null: each spans the
 * interval from one of its boundaries, its prices hold together, it has an amount traded only where
 * its price is the traded one, and no two are of one interval. [ordering] is the order they are to
 * be in; null takes either, as long as it is one.
 */
internal fun candlesFault(
    market: VenueMarket,
    candles: List<Candle>,
    kind: PriceKind,
    interval: CandleInterval,
    ordering: CursorResultOrdering?,
): String? {
  val assets = setOf(market.instrument.base, market.instrument.quote)
  val ascending = candles.zipWithNext().all { (a, b) -> a.endAt <= b.startAt }
  val descending = candles.zipWithNext().all { (a, b) -> b.endAt <= a.startAt }
  return when {
    candles.any { !aligned(it, interval) } ->
        "a candle does not start on a boundary of $interval and last for one interval: " +
            candles.first { !aligned(it, interval) }.let { "${it.startAt} to ${it.endAt}" }
    candles.any {
      it.low > it.high || it.open !in it.low..it.high || it.close !in it.low..it.high
    } -> "a candle's open or close is outside the range from its low to its high"
    candles.any { it.low.signum() <= 0 } -> "a candle has a price that is not above zero"
    ordering == CursorResultOrdering.CHRONOLOGICAL && !ascending ->
        "the candles are not ordered oldest first, each after the one before it"
    ordering == CursorResultOrdering.REVERSE_CHRONOLOGICAL && !descending ->
        "the candles are not ordered newest first, each before the one before it"
    !ascending && !descending -> "the candles are in neither oldest-first nor newest-first order"
    kind != PriceKind.TRADED && candles.any { it.volume != null || it.turnover != null } ->
        "a candle of the $kind price has an amount traded"
    candles.any { candle ->
      listOfNotNull(candle.volume, candle.turnover).any {
        it.asset !in assets || it.value.signum() < 0
      }
    } -> "a candle's volume or turnover is negative, or is in neither asset of the market"
    else -> null
  }
}

/**
 * What sets [candles], made from a market's trades, apart from [trades], the market's recent ones
 * read at [readAt], or null; and how many candles the trades could be held against. A candle that
 * was complete when the trades were read holds every trade of its interval between its low and its
 * high, and one the trades cover whole opens, closes and peaks as they do.
 */
internal fun candlesAgainstTrades(
    candles: List<Candle>,
    trades: List<Trade>,
    readAt: Instant,
): Pair<Int, String?> {
  val from = trades.firstOrNull()?.observedAt ?: return 0 to null
  var compared = 0
  for (candle in candles.filter { it.endAt <= readAt }) {
    val within = trades.filter { it.observedAt >= candle.startAt && it.observedAt < candle.endAt }
    if (within.isEmpty()) continue
    compared++
    val prices = within.map { it.price }
    val said = "the candle from ${candle.startAt}"
    if (prices.any { it < candle.low || it > candle.high })
        return compared to
            "$said has a low of ${candle.low} and a high of ${candle.high}, and a " +
                "trade in it was at " +
                "${prices.first { it < candle.low || it > candle.high }}, which is outside " +
                "that range"
    if (candle.startAt <= from) continue
    val made = listOf(prices.first(), prices.max(), prices.min(), prices.last())
    val given = listOf(candle.open, candle.high, candle.low, candle.close)
    if (made.zip(given).any { (a, b) -> a.compareTo(b) != 0 })
        return compared to
            "$said has an open, high, low and close of $given, but its trades give $made"
  }
  return compared to null
}

internal fun List<VenueMarket>.names(): String = joinToString { it.instrument.name() }
