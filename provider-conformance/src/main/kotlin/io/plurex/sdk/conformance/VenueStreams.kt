package io.plurex.sdk.conformance

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.DataSource
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.IndicativeFunding
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OpenInterest
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.Price
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.StatisticsField
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueStreamMessage
import java.math.BigDecimal
import java.util.TreeMap
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Keeps the state that one market's messages on a stream build up, and checks each message against
 * the rules of its kind. [reset] and [update] return what is wrong with the message, or null.
 */
internal abstract class StreamFollower<T> {
  abstract fun reset(value: T, now: Instant): String?

  abstract fun update(value: T, now: Instant): String?
}

/**
 * What a follower needs: the market it follows, the run's settings, and when the stream was opened.
 */
internal class Following(
    val market: VenueMarket,
    val config: VenueConformanceConfig,
    val since: Instant,
) {
  fun timeFault(observedAt: Instant?, receivedAt: Instant, now: Instant): String? =
      timeFault(observedAt, receivedAt, now, since, config.clockSkew)
}

/**
 * Keeps a book from a stream as a program would. A reset replaces the book, an update sets each
 * level it names, and a size of zero removes a level. After each message, the book must be valid
 * and no deeper than the market declares.
 */
internal class BookFollower(private val of: Following) : StreamFollower<OrderBookL2>() {
  val bids = TreeMap<BigDecimal, BigDecimal>(Comparator.reverseOrder())
  val asks = TreeMap<BigDecimal, BigDecimal>()
  private val depth = of.market.data.orderBookL2?.subscribeDepth

  fun top(): Pair<BigDecimal?, BigDecimal?> = bids.firstEntry()?.key to asks.firstEntry()?.key

  override fun reset(value: OrderBookL2, now: Instant): String? {
    bookFault(of.market, value, depth)?.let {
      return it
    }
    bids.clear()
    asks.clear()
    value.bids.forEach { bids[it.price.stripTrailingZeros()] = it.size }
    value.asks.forEach { asks[it.price.stripTrailingZeros()] = it.size }
    return of.timeFault(value.observedAt, value.receivedAt, now)
  }

  override fun update(value: OrderBookL2, now: Instant): String? {
    (value.bids + value.asks)
        .firstNotNullOfOrNull { levelFault(of.market, it, inUpdate = true) }
        ?.let {
          return it
        }
    if (value.bids.isEmpty() && value.asks.isEmpty()) return "an update that changes no level"
    for ((side, levels) in listOf(bids to value.bids, asks to value.asks)) {
      for (level in levels) {
        val price = level.price.stripTrailingZeros()
        if (level.size.signum() == 0) side.remove(price) else side[price] = level.size
      }
    }
    val bid = bids.firstEntry()?.key
    val ask = asks.firstEntry()?.key
    return when {
      bid != null && ask != null && bid >= ask ->
          "the order book kept from the stream is crossed: the best bid $bid is not " +
              "below the best ask $ask"
      depth != null && (bids.size > depth || asks.size > depth) ->
          "the order book kept from the stream has ${bids.size} bids and ${asks.size} " +
              "asks, but the declared depth is $depth"
      else -> of.timeFault(value.observedAt, value.receivedAt, now)
    }
  }
}

/**
 * Follows a stream of trades. It sends the recent trades first and then each new one, oldest first.
 */
internal class TradesFollower(private val of: Following) : StreamFollower<List<Trade>>() {
  private var newest: Instant? = null

  override fun reset(value: List<Trade>, now: Instant): String? {
    newest = null
    return tradesFault(of.market, value, now, of.config.clockSkew)
  }

  override fun update(value: List<Trade>, now: Instant): String? {
    if (value.isEmpty()) return "an update that contains no trade"
    tradesFault(of.market, value, now, of.config.clockSkew)?.let {
      return it
    }
    val before = newest
    newest = value.last().observedAt
    return if (before != null && value.first().observedAt < before)
        "a trade in an update, at ${value.first().observedAt}, is older than the update before it"
    else null
  }
}

/**
 * Follows a stream of candles. It sends the recent candles first, ending with the one now forming.
 * Each update then sends that candle again with its changes, or the next candle, which completes
 * it.
 */
internal class CandlesFollower(
    private val of: Following,
    private val kind: PriceKind,
    private val interval: CandleInterval,
) : StreamFollower<List<Candle>>() {
  val candles = mutableListOf<Candle>()

  private fun fault(value: List<Candle>, now: Instant): String? =
      candlesFault(of.market, value, kind, interval, CursorResultOrdering.CHRONOLOGICAL)
          ?: value
              .lastOrNull()
              ?.takeIf { it.startAt > now + of.config.clockSkew }
              ?.let { "a candle starts at ${it.startAt}, which is after the current time, $now" }

  override fun reset(value: List<Candle>, now: Instant): String? {
    val forming =
        value.lastOrNull() ?: return "a reset that contains no candle, not even the one now forming"
    fault(value, now)?.let {
      return it
    }
    if (forming.endAt < now - of.config.clockSkew)
        return "the last candle in the reset ended at ${forming.endAt}, so it is not the " +
            "candle now forming"
    candles.clear()
    candles += value
    return null
  }

  override fun update(value: List<Candle>, now: Instant): String? {
    if (value.isEmpty()) return "an update that contains no candle"
    fault(value, now)?.let {
      return it
    }
    for (candle in value) {
      val last = candles.lastOrNull()
      when {
        last == null -> candles += candle
        candle.startAt == last.startAt -> candles[candles.lastIndex] = candle
        candle.startAt >= last.endAt -> candles += candle
        else ->
            return "an update to the candle from ${candle.startAt}, which is before the " +
                "candle already held, from ${last.startAt}"
      }
    }
    return null
  }
}

/**
 * Follows a stream where every message has the whole value, so only the last one needs to be kept.
 */
internal class WholeFollower<T>(private val fault: (T, Instant) -> String?) : StreamFollower<T>() {
  var last: T? = null
    private set

  override fun reset(value: T, now: Instant): String? = fault(value, now).also { last = value }

  override fun update(value: T, now: Instant): String? = reset(value, now)
}

internal fun priceFault(of: Following, kind: PriceKind, price: Price, now: Instant): String? =
    when {
      price.kind != kind -> "a price of the kind ${price.kind}, but $kind was asked for"
      price.price != null && price.price!!.signum() <= 0 ->
          "a price of ${price.price}, which is not above zero"
      else -> of.timeFault(price.observedAt, price.receivedAt, now)
    }

internal fun statisticsFault(of: Following, statistics: MarketStatistics, now: Instant): String? {
  val declared = of.market.data.statistics
  val given = StatisticsField.entries.filter { statistics.field(it) != null }
  val undeclared = given - declared?.supportedFields.orEmpty().toSet()
  val high = statistics.high
  val low = statistics.low
  return when {
    statistics.window != declared?.window ->
        "the window ${statistics.window}, but the market declares ${declared?.window}"
    undeclared.isNotEmpty() -> "the fields $undeclared, which the market does not declare"
    high != null && low != null && low > high -> "a low of $low, which is above the high of $high"
    listOfNotNull(statistics.open, high, low, statistics.previousClose).any { it.signum() <= 0 } ->
        "a price that is not above zero"
    listOfNotNull(statistics.volumeBase, statistics.volumeQuote).any { it.signum() < 0 } ->
        "a volume below zero"
    else -> of.timeFault(statistics.observedAt, statistics.receivedAt, now)
  }
}

internal fun fundingFault(of: Following, funding: IndicativeFunding, now: Instant): String? {
  val terms = of.market.fundingTerms
  val rate = funding.rate
  val next = funding.nextFundingTime
  return when {
    rate != null && terms?.rateCap != null && rate > terms.rateCap ->
        "a rate of $rate, which is above the cap ${terms.rateCap} the market declares"
    rate != null && terms?.rateFloor != null && rate < terms.rateFloor ->
        "a rate of $rate, which is below the floor ${terms.rateFloor} the market declares"
    next != null && next < now - of.config.clockSkew ->
        "the next funding at $next, which is before the current time, $now"
    else -> of.timeFault(funding.observedAt, funding.receivedAt, now)
  }
}

internal fun openInterestFault(of: Following, interest: OpenInterest, now: Instant): String? {
  val declared = of.market.data.openInterest?.unit
  val amount = interest.amount
  return when {
    interest.unit != declared -> "in ${interest.unit}, but the market declares $declared"
    amount != null && amount.signum() < 0 -> "an amount of $amount, which is below zero"
    else -> of.timeFault(interest.observedAt, interest.receivedAt, now)
  }
}

/**
 * One kind of stream that a venue can have: how to open it, how to check its messages, and how to
 * compare it with what the venue's reads return. A different price kind or candle interval is a
 * different kind of stream.
 */
internal class VenueStreamKind<T>(
    val name: String,
    val call: VenueCall,
    val kind: PriceKind? = null,
    val interval: CandleInterval? = null,
    /** The part of a check's ID that names this kind: its name, without a candle's interval. */
    val id: String = name.replace(' ', '-'),
    val open: ExecutionVenue.(List<Instrument>, Credential?) -> Flow<VenueStreamMessage<T>>,
    val follower: (Following) -> StreamFollower<T>,
    /**
     * Compares the present state of the stream for one market with what the venue returns when
     * read, and returns a description of what was compared. Null when the market has nothing to
     * compare it with.
     */
    val beside:
        suspend (VenueCheckContext, VenueMarket, suspend () -> StreamFollower<T>) -> String? =
        { _, _, _ ->
          null
        },
) {
  fun offeredBy(venue: Venue, market: VenueMarket): Boolean =
      venue.offers(market, call, kind, interval)

  override fun toString(): String = name
}

private val L2_STREAM =
    VenueStreamKind(
        name = "order book",
        call = VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S,
        open = { instruments, credential -> subscribeToOrderBookL2s(instruments, credential) },
        follower = { BookFollower(it) },
        beside = { context, market, current ->
          if (!context.described.offers(market, VenueCall.GET_ORDER_BOOK_L2)) null
          else {
            context.agree(
                "The order book kept from the stream and the order book read alongside it") {
                  val read = context.venue.getOrderBookL2(market.instrument, context.credential)
                  topsApart((current() as BookFollower).top(), read.top(), context.config.tolerance)
                }
            "the order book kept from the stream agrees with the order book read"
          }
        })

private val L1_STREAM =
    VenueStreamKind(
        name = "best bid and ask",
        call = VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S,
        open = { instruments, credential -> subscribeToOrderBookL1s(instruments, credential) },
        follower = { of ->
          WholeFollower { book: OrderBookL1, now ->
            topFault(of.market, book) ?: of.timeFault(book.observedAt, book.receivedAt, now)
          }
        },
        beside = { context, market, current ->
          val venue = context.venue
          val emulated = market.data.orderBookL1?.subscribeSource == DataSource.EMULATED
          suspend fun streamed() = (current() as WholeFollower<OrderBookL1>).last!!.top()
          when {
            context.described.offers(market, VenueCall.GET_ORDER_BOOK_L2) -> {
              context.agree("The best bid and ask streamed and the top of the order book read") {
                val read = venue.getOrderBookL2(market.instrument, context.credential)
                topsApart(streamed(), read.top(), context.config.tolerance)
              }
              if (emulated) "it agrees with the order book it is made from"
              else "it agrees with the order book"
            }
            context.described.offers(market, VenueCall.GET_ORDER_BOOK_L1) -> {
              context.agree("The best bid and ask streamed and the one read alongside it") {
                val read = venue.getOrderBookL1(market.instrument, context.credential)
                topsApart(streamed(), read.top(), context.config.tolerance)
              }
              "it agrees with the one read"
            }
            else -> null
          }
        })

private val TRADES_STREAM =
    VenueStreamKind(
        name = "trade",
        call = VenueCall.SUBSCRIBE_TO_TRADES,
        open = { instruments, credential -> subscribeToTrades(instruments, credential) },
        follower = { TradesFollower(it) })

private fun priceStream(kind: PriceKind) =
    VenueStreamKind(
        name = "${kind.name.lowercase()} price",
        call = VenueCall.SUBSCRIBE_TO_PRICES,
        kind = kind,
        open = { instruments, credential -> subscribeToPrices(instruments, kind, credential) },
        follower = { of ->
          WholeFollower { price: Price, now -> priceFault(of, kind, price, now) }
        },
        beside = { context, market, current ->
          if (!context.described.offers(market, VenueCall.GET_PRICE, kind)) null
          else {
            context.agree("The $kind price streamed and the one read alongside it") {
              val read = context.venue.getPrice(market.instrument, kind, context.credential).price
              val streamed = (current() as WholeFollower<Price>).last!!.price
              when {
                read == null || streamed == null -> null
                near(read, streamed, context.config.tolerance) -> null
                else -> "$streamed streamed and $read read"
              }
            }
            "it agrees with the price read"
          }
        })

private val STATISTICS_STREAM =
    VenueStreamKind(
        name = "statistics",
        call = VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS,
        open = { instruments, credential -> subscribeToMarketStatistics(instruments, credential) },
        follower = { of ->
          WholeFollower { statistics: MarketStatistics, now ->
            statisticsFault(of, statistics, now)
          }
        })

private val FUNDING_STREAM =
    VenueStreamKind(
        name = "indicative funding",
        call = VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS,
        open = { instruments, credential ->
          subscribeToIndicativeFundings(instruments, credential)
        },
        follower = { of ->
          WholeFollower { funding: IndicativeFunding, now -> fundingFault(of, funding, now) }
        })

private val OPEN_INTEREST_STREAM =
    VenueStreamKind(
        name = "open interest",
        call = VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS,
        open = { instruments, credential -> subscribeToOpenInterests(instruments, credential) },
        follower = { of ->
          WholeFollower { interest: OpenInterest, now -> openInterestFault(of, interest, now) }
        })

private fun candleStream(kind: PriceKind, interval: CandleInterval) =
    VenueStreamKind(
        name = "$interval ${kind.name.lowercase()} candle",
        id = "${kind.name.lowercase()}-candle",
        call = VenueCall.SUBSCRIBE_TO_CANDLES,
        kind = kind,
        interval = interval,
        open = { instruments, credential ->
          subscribeToCandles(instruments, kind, interval, credential)
        },
        follower = { CandlesFollower(it, kind, interval) },
        beside = { context, market, current ->
          val emulated = market.data.candles.of(kind)?.subscribeSource == DataSource.EMULATED
          if (!emulated ||
              kind != PriceKind.TRADED ||
              !context.described.offers(market, VenueCall.GET_RECENT_TRADES))
              null
          else {
            val trades = context.venue.getRecentTrades(market.instrument, context.credential)
            val readAt = trades.lastOrNull()?.receivedAt ?: context.config.clock.now()
            val candles = (current() as CandlesFollower).candles.toList()
            val (compared, fault) = candlesAgainstTrades(candles, trades, readAt)
            fault?.let {
              fail("The candles made from trades and the trades read alongside them: $it")
            }
            if (compared == 0)
                "none of the recent trades fell within a candle that has ended, so " +
                    "there was nothing to compare"
            else "$compared candles agree with the trades they are made from"
          }
        })

/** The ID of every kind of stream, in the order they are checked. */
internal val STREAM_KIND_IDS: List<String> =
    (listOf(L2_STREAM, L1_STREAM, TRADES_STREAM) +
            PriceKind.entries.map { priceStream(it) } +
            listOf(STATISTICS_STREAM, FUNDING_STREAM, OPEN_INTEREST_STREAM) +
            PriceKind.entries.map { candleStream(it, CandleInterval.MINUTE_1) })
        .map { it.id }

/**
 * The kinds of stream that both the venue and [market] support. Each kind of candle uses one
 * interval.
 */
internal fun streamKindsOf(venue: Venue, market: VenueMarket): List<VenueStreamKind<*>> =
    (listOf(L2_STREAM, L1_STREAM, TRADES_STREAM) +
            PriceKind.entries.map { priceStream(it) } +
            listOf(STATISTICS_STREAM, FUNDING_STREAM, OPEN_INTEREST_STREAM) +
            PriceKind.entries.mapNotNull { kind ->
              market.data.candles
                  .of(kind)
                  ?.takeIf { it.subscribeSource != null }
                  ?.supportedSubscribeIntervals
                  ?.minOrNull()
                  ?.let { candleStream(kind, it) }
            })
        .filter { it.offeredBy(venue, market) }

/**
 * The kinds of stream that [market] or the venue does not support. For candles, the stream uses an
 * interval that the market does not accept, or any interval if it has no candle stream of that
 * price kind.
 */
internal fun streamKindsLackedBy(venue: Venue, market: VenueMarket): List<VenueStreamKind<*>> =
    (listOf(L2_STREAM, L1_STREAM, TRADES_STREAM) +
            PriceKind.entries.map { priceStream(it) } +
            listOf(STATISTICS_STREAM, FUNDING_STREAM, OPEN_INTEREST_STREAM) +
            PriceKind.entries.mapNotNull { kind ->
              val series = market.data.candles.of(kind)?.takeIf { it.subscribeSource != null }
              val interval =
                  if (series == null) CandleInterval.MINUTE_1
                  else
                      (CandleInterval.entries - series.supportedSubscribeIntervals.toSet())
                          .firstOrNull()
              interval?.let { candleStream(kind, it) }
            })
        .filter { !it.offeredBy(venue, market) }

/**
 * One stream that a check follows. It is opened on [markets], and every message is applied in the
 * order it arrived. Every stream must keep these rules:
 *
 * - a message names a market the stream was opened on;
 * - a market's first message is a reset;
 * - each message is valid for its kind of stream.
 */
internal class StreamRun<T>(
    private val kind: VenueStreamKind<T>,
    private val markets: List<VenueMarket>,
    private val context: VenueCheckContext,
) {
  private val opened = context.config.clock.now()
  private val observer = StreamObserver {
    kind.open(context.venue, markets.map { it.instrument }, context.credential)
  }
  private val followers =
      markets.associate {
        it.instrument to kind.follower(Following(it, context.config, since = opened))
      }
  private val wasReset = mutableSetOf<Instrument>()
  private var applied = 0
  private val what = "The ${kind.name} stream of ${markets.names()}"

  var resets = 0
    private set

  var updates = 0
    private set

  fun start(scope: CoroutineScope) = observer.start(scope)

  suspend fun stop() = observer.stop()

  fun held(instrument: Instrument): StreamFollower<T> = followers.getValue(instrument)

  /** Applies the messages that arrived since the last call, and fails on one that breaks a rule. */
  fun advance() {
    val messages = observer.messages
    val now = context.config.clock.now()
    while (applied < messages.size) {
      val message = messages[applied++]
      val instrument = message.instrument
      val follower =
          followers[instrument]
              ?: fail(
                  "$what sent a message for ${instrument.name()}, which it was not " +
                      "opened for, as message $applied")
      val fault =
          when (message) {
            is VenueStreamMessage.Reset -> {
              wasReset += instrument
              resets++
              follower.reset(message.value, now)
            }
            is VenueStreamMessage.Update -> {
              ensure(instrument in wasReset) {
                "$what sent an update for ${instrument.name()} before a reset for it, " +
                    "as message $applied"
              }
              updates++
              follower.update(message.value, now)
            }
          }
      if (fault != null) {
        val which = if (message is VenueStreamMessage.Reset) "a reset" else "an update"
        fail("$what, message $applied, $which for ${instrument.name()}: $fault")
      }
    }
  }

  private fun ensureOpen() {
    val failure = observer.failure
    if (failure != null)
        fail(
            "$what failed after ${observer.messages.size} messages: " +
                ((failure as? ExecutionHostException)?.error?.inFull() ?: "${failure.message}"))
    ensure(!observer.ended) {
      "$what ended after ${observer.messages.size} messages without an error. A stream " +
          "must end only with an error"
    }
  }

  /**
   * Waits for a reset of every market the stream was opened on, and fails if any is missing when
   * the run's patience runs out. Even a quiet market has a state to send.
   */
  suspend fun awaitResets() {
    val within = context.config.streamPatience
    observer.await(within) { sent ->
      markets.all { market ->
        sent.any { it is VenueStreamMessage.Reset && it.instrument == market.instrument }
      }
    }
    advance()
    ensureOpen()
    val missing = markets.filter { it.instrument !in wasReset }
    ensure(missing.isEmpty()) {
      "$what did not send a reset for ${missing.names()} within $within; it sent " +
          "${observer.messages.size} messages"
    }
  }

  /**
   * Waits for an update, and returns whether one came. It does not fail without one, because a
   * quiet market sends none.
   */
  suspend fun awaitUpdate(): Boolean {
    observer.await(context.config.quietPatience) { sent ->
      sent.any { it is VenueStreamMessage.Update }
    }
    advance()
    ensureOpen()
    return updates > 0
  }
}
