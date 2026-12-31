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

/** Whether the venue declares that it supports [call]. */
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

/** Whether the market supports [call] at all, for any price kind and any variant of a listing. */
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

/** Whether both the venue and [market] support the call with these arguments. */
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

/** An instrument that does not exist, of a kind that the venue supports. */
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

/** A credential for a provider that does not exist, which the venue under test must refuse. */
internal fun Venue.credentialOfAnother(): Credential =
    Credential.ApiKey("not-${credential?.providerId ?: id}", "conformance", "conformance")

/**
 * Every item of a paged listing of a venue. Follows the cursor until the listing ends, or until
 * [enough] is true of the items read. Fails when a cursor is returned twice, or when the listing
 * has not ended within [mostPages].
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
 * Requires [call] to be refused with [code], and returns the error. Only the code is compared. The
 * message is for people to read and can change.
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
 * Requires [call] to be refused with [code] and to name at least one issue, and returns the error.
 * If [named] is true, an issue must also give a path.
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
 * Follows a stream that should not open. If the stream is refused when it is opened, or fails while
 * it is followed, the error is thrown. If it does open, the return value describes what it did.
 */
internal suspend fun <T> VenueCheckContext.outcomeOf(open: () -> Flow<T>): String {
  val first = withTimeoutOrNull(config.patience) { listOf(open().firstOrNull()) }
  return when {
    first == null -> "a stream that was still open after ${config.patience} and had sent nothing"
    first.single() == null -> "a stream that ended without an error"
    else -> "a stream that sent ${brief(first.single())}"
  }
}

/** An answer as text for a report, cut to a readable length. */
internal fun brief(answer: Any?): String =
    answer.toString().let { if (it.length > 200) it.take(200) + "..." else it }

/**
 * Compares two views of a moving market by calling [differs], which returns null when they agree.
 * It tries up to three times, and then fails with what the last try found.
 */
internal suspend fun VenueCheckContext.agree(what: String, differs: suspend () -> String?) {
  var last: String? = null
  repeat(3) { attempt ->
    if (attempt > 0) delay(pollInterval(config.patience))
    last = differs() ?: return
  }
  fail("$what: $last")
}

/**
 * Whether two prices of a moving market differ by no more than [tolerance], which is a fraction.
 */
internal fun near(one: BigDecimal, other: BigDecimal, tolerance: BigDecimal): Boolean =
    (one - other).abs() <= one.abs().max(other.abs()).multiply(tolerance)

/**
 * Describes how the tops of two books of one market differ by more than [tolerance], or returns
 * null.
 */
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

/**
 * What is wrong with a level of [market]'s book, or null. Only an update may have a size of zero.
 */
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
 * What is wrong with a whole book of [market], from a read or a reset, or null. It checks each
 * level and the order of the levels, that the book is not crossed, and that neither side is deeper
 * than [depth].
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
 * What is wrong with the times of a value, or null. The venue's time must not be in the future. The
 * plugin's time must not be in the future, or before [since], which is when the value was
 * requested. Each may be off by up to [skew].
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
 * What is wrong with trades of [market], or null. Each must have a price and a size above zero, and
 * they must be ordered oldest first. A trade must name the taker's side if the market declares that
 * trades do, and must not otherwise. The same applies to IDs, and no two may be the same.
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

/**
 * Whether [candle] starts on a boundary of [interval], counted from the epoch, and lasts one
 * interval.
 */
private fun aligned(candle: Candle, interval: CandleInterval): Boolean =
    candle.endAt - candle.startAt == interval.length &&
        Math.floorMod(candle.startAt.epochSeconds, interval.length.inWholeSeconds) == 0L &&
        candle.startAt.nanosecondsOfSecond == 0

/**
 * What is wrong with candles of [market], of one price kind and [interval], or null. Each must
 * start on a boundary of the interval and last for one interval, and its open and close must be
 * between its low and its high. Only candles of the traded price may have a volume or turnover. No
 * two candles may cover the same interval. [ordering] is the order they must be in. If it is null,
 * they may be oldest first or newest first.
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
 * Compares candles made from a market's trades with [trades], the market's recent trades read at
 * [readAt]. Returns how many candles could be compared, and what is wrong or null. Only candles
 * that had ended by then are compared. All trades within a candle must be between its low and its
 * high. If [trades] covers the whole candle, its open, high, low and close must also match those
 * trades.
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
