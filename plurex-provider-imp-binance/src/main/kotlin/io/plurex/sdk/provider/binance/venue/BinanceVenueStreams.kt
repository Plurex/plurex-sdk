@file:UseSerializers(BigDecimalSerializer::class)

package io.plurex.sdk.provider.binance.venue

import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookL2Translator
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.execution.venue.lostPlace
import io.plurex.sdk.provider.binance.client.BinanceDepth
import io.plurex.sdk.provider.binance.client.BinanceKline
import io.plurex.sdk.provider.binance.client.BinanceKlineSeries
import io.plurex.sdk.provider.binance.client.BinancePremiumIndex
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinancePublicTrade
import io.plurex.sdk.provider.binance.client.BinanceTicker
import io.plurex.sdk.provider.binance.client.BinanceTop
import io.plurex.sdk.provider.binance.client.toLevel
import io.plurex.sdk.provider.binance.pairOf
import io.plurex.sdk.provider.lib.json.BigDecimalEmptyStringSerializer
import io.plurex.sdk.provider.lib.json.BigDecimalSerializer
import java.math.BigDecimal
import java.util.TreeSet
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/*
 * Binance's public streams as a venue's streams: each a reset of every market, then its updates.
 */

/** A market's name as a stream names it: its symbol in lower case. */
private val VenueMarket.streamSymbol: String
  get() = symbol.lowercase()

/** The changes to a book since the event before: the levels that changed, with their new sizes. */
@Serializable
internal data class BinanceDepthEvent(
    @SerialName("E") val eventTime: Long? = null,
    @SerialName("T") val transactionTime: Long? = null,
    /** The number of the first change in the event, and of the last. */
    @SerialName("U") val first: Long,
    @SerialName("u") val last: Long,
    /** The number of the last change in the event before, which a futures product sends. */
    @SerialName("pu") val previous: Long? = null,
    @SerialName("b") val bids: List<List<BigDecimal>> = emptyList(),
    @SerialName("a") val asks: List<List<BigDecimal>> = emptyList(),
)

/**
 * Books from the diff depth stream, which sends every level that changed, each with its new total
 * size, and never the book itself. So a market's reset is its book as [read] reads it once Binance
 * has accepted the subscription, and the changes are laid over it, joined by the numbers Binance
 * gives both: a book read says the last change in it, and an event the first and the last of its
 * own.
 * - On spot an event follows the book when it starts at or before the change after the book's last,
 *   and an event after that follows the one before when it starts at the next change.
 * - On a futures product ([chained]) the first event to follow the book is the one that spans its
 *   last change, and each event after says the last change of the one before.
 *
 * An event that is all before the book is in it already, and is left out. A book that was read from
 * before the first event the stream saw is read again, since Binance's reads can be behind its
 * stream. Once the changes are joined, one that does not follow the last is a change missed: the
 * book held is no longer Binance's, and the stream ends as having lost its place.
 *
 * A book is read to [BINANCE_BOOK_READ_DEPTH] levels and told to [BINANCE_BOOK_STREAM_DEPTH]. What
 * rested beyond the levels read is not known unless it changes, so when the levels told come to
 * reach past those that were read, the book is read again and the market reset: nothing is told of
 * a level the stream does not know.
 */
internal class BinanceBookStream(
    markets: List<VenueMarket>,
    private val clock: Clock,
    private val chained: Boolean,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** A market's book, to [BINANCE_BOOK_READ_DEPTH] levels. */
    private val read: suspend (VenueMarket) -> BinanceDepth,
) : BinancePublicStream<OrderBookL2>(markets, timeSource) {

  private inner class Book(val market: VenueMarket) {
    val translator = OrderBookL2Translator(market.instrument, BINANCE_BOOK_STREAM_DEPTH)

    /** The number of the last change in the book held. */
    var at = 0L

    /** Whether an event has been laid over the book read, which every one after must follow. */
    var joined = false

    /** The worst price read of each side, null where the side was read whole. */
    var floor: BigDecimal? = null
    var ceiling: BigDecimal? = null
    val toldBids = TreeSet<BigDecimal>()
    val toldAsks = TreeSet<BigDecimal>()

    fun reset(depth: BinanceDepth): VenueStreamMessage<OrderBookL2> {
      val book = depth.toOrderBookL2(clock.now())
      at = depth.lastUpdateId
      joined = false
      floor = book.bids.takeIf { it.size >= BINANCE_BOOK_READ_DEPTH }?.last()?.price
      ceiling = book.asks.takeIf { it.size >= BINANCE_BOOK_READ_DEPTH }?.last()?.price
      val reset = translator.snapshot(book)
      toldBids.clear()
      toldAsks.clear()
      reset.value.bids.mapTo(toldBids) { it.price }
      reset.value.asks.mapTo(toldAsks) { it.price }
      return reset
    }

    fun change(event: BinanceDepthEvent): VenueStreamMessage<OrderBookL2>? {
      val levels =
          bookOf(
              event.bids, event.asks, millis(event.transactionTime ?: event.eventTime), clock.now())
      val update = translator.absoluteDeltas(levels)
      at = event.last
      joined = true
      update?.value?.bids?.forEach { it.tell(toldBids) }
      update?.value?.asks?.forEach { it.tell(toldAsks) }
      return update
    }

    private fun OrderBookLevel.tell(told: TreeSet<BigDecimal>) {
      if (size.signum() > 0) told.add(price) else told.remove(price)
    }

    /** Whether the levels told reach past the levels that were read, on either side. */
    fun pastWhatWasRead(): Boolean {
      val low = floor
      val high = ceiling
      return (low != null &&
          (toldBids.size < BINANCE_BOOK_STREAM_DEPTH || toldBids.first() < low)) ||
          (high != null && (toldAsks.size < BINANCE_BOOK_STREAM_DEPTH || toldAsks.last() > high))
    }

    /** Where [event] falls against the book held. */
    fun place(event: BinanceDepthEvent): Place =
        if (chained) {
          val previous = event.previous
          when {
            joined -> if (previous == at) Place.NEXT else Place.AHEAD
            event.last < at -> Place.BEFORE
            event.first <= at || previous == at -> Place.NEXT
            else -> Place.AHEAD
          }
        } else {
          when {
            event.last <= at -> Place.BEFORE
            event.first <= at + 1 -> Place.NEXT
            else -> Place.AHEAD
          }
        }
  }

  private enum class Place {
    BEFORE,
    NEXT,
    AHEAD,
  }

  /** A market is here once its book has been read. */
  private val books = HashMap<Instrument, Book>()

  override fun streamOf(market: VenueMarket): String = "${market.streamSymbol}@depth@100ms"

  override suspend fun subscribed(
      markets: List<VenueMarket>
  ): List<VenueStreamMessage<OrderBookL2>> =
      markets.together(read).map { (market, depth) ->
        Book(market).also { books[market.instrument] = it }.reset(depth)
      }

  override suspend fun pushed(
      market: VenueMarket,
      frame: JsonObject,
  ): List<VenueStreamMessage<OrderBookL2>> {
    // A change pushed before the book was read is in the book, or the book is read again.
    val book = books[market.instrument] ?: return emptyList()
    val event = json.decodeFromJsonElement<BinanceDepthEvent>(frame)
    val messages = mutableListOf<VenueStreamMessage<OrderBookL2>>()
    var readAgain = false
    while (true) {
      when (book.place(event)) {
        Place.BEFORE -> return messages
        Place.NEXT -> {
          book.change(event)?.let { messages += it }
          if (book.pastWhatWasRead()) messages += readAgain(book, from = book.at)
          return messages
        }
        Place.AHEAD -> {
          if (book.joined || readAgain)
              throw lostPlace(
                  market.instrument,
                  "after update ${book.at}, Binance's order book sent updates ${event.first} " +
                      "to ${event.last}, so the updates between were missed")
          // The book that was read is older than the stream: one that reaches the event is read.
          val reach = if (chained) event.previous ?: (event.first - 1) else event.first - 1
          messages += readAgain(book, from = reach)
          readAgain = true
        }
      }
    }
  }

  /**
   * The market's book read again, as its reset, from no earlier than change [from]. Binance's reads
   * can be a moment behind its stream, so one that is behind is waited out and read again.
   */
  private suspend fun readAgain(book: Book, from: Long): VenueStreamMessage<OrderBookL2> {
    repeat(READ_ATTEMPTS) { attempt ->
      if (attempt > 0) delay(READ_WAIT)
      val depth = read(book.market)
      if (depth.lastUpdateId >= from) return book.reset(depth)
    }
    throw lostPlace(
        book.market.instrument,
        "Binance's snapshot of the order book stayed behind its stream of updates")
  }

  private companion object {
    const val READ_ATTEMPTS = 5
    val READ_WAIT = 250.milliseconds
  }
}

/**
 * The top of a book as the partial depth stream pushes it: its best levels, whole. Spot's says the
 * last change in it with [lastUpdateId] and no time; a futures product's is shaped as a change to
 * the book is, and says its last change with [last].
 */
@Serializable
internal data class BinancePartialDepthEvent(
    val lastUpdateId: Long? = null,
    @SerialName("u") val last: Long? = null,
    @SerialName("E") val eventTime: Long? = null,
    @SerialName("T") val transactionTime: Long? = null,
    val bids: List<List<BigDecimal>>? = null,
    val asks: List<List<BigDecimal>>? = null,
    @SerialName("b") val futuresBids: List<List<BigDecimal>>? = null,
    @SerialName("a") val futuresAsks: List<List<BigDecimal>>? = null,
) {
  fun toTop(): BinanceTop =
      BinanceTop(
          bid = (bids ?: futuresBids)?.firstOrNull()?.toLevel(),
          ask = (asks ?: futuresAsks)?.firstOrNull()?.toLevel(),
          updateId = lastUpdateId ?: last,
          time = transactionTime ?: eventTime,
      )
}

/**
 * Best bids and asks from the partial depth stream, which pushes the top levels of a book, whole,
 * at most every 100 milliseconds and only when the book changed. Binance has a stream of the best
 * bid and ask alone, which pushes every change as it happens: thousands a second for a handful of
 * its busiest contracts, each a state that the next replaces. The top of the book at the pace
 * Binance itself sets for a book is what a stream of states is for, so that is what is followed,
 * and nothing is left out or held back here.
 *
 * A market's reset is its best bid and ask as [read] reads it once Binance has accepted the
 * subscription. Both carry the number of the book's last change, so a push that is not after the
 * one read is left out, and each one after that differs is an update.
 */
internal class BinanceTopStream(
    markets: List<VenueMarket>,
    private val clock: Clock,
    timeSource: TimeSource = TimeSource.Monotonic,
    private val read: suspend (VenueMarket) -> BinanceTop,
) : BinancePublicStream<OrderBookL1>(markets, timeSource) {
  private class Held(var updateId: Long?, var top: OrderBookL1)

  private val held = HashMap<Instrument, Held>()

  override fun streamOf(market: VenueMarket): String = "${market.streamSymbol}@depth5@100ms"

  override suspend fun subscribed(
      markets: List<VenueMarket>
  ): List<VenueStreamMessage<OrderBookL1>> =
      markets.together(read).map { (market, read) ->
        val top = read.toOrderBookL1(clock.now())
        held[market.instrument] = Held(read.updateId, top)
        VenueStreamMessage.Reset(market.instrument, top)
      }

  override suspend fun pushed(
      market: VenueMarket,
      frame: JsonObject,
  ): List<VenueStreamMessage<OrderBookL1>> {
    val last = held[market.instrument] ?: return emptyList()
    val pushed = json.decodeFromJsonElement<BinancePartialDepthEvent>(frame).toTop()
    val id = pushed.updateId
    if (id != null && last.updateId?.let { id <= it } == true) return emptyList()
    val top = pushed.toOrderBookL1(clock.now())
    val same = top.bid.sameAs(last.top.bid) && top.ask.sameAs(last.top.ask)
    last.updateId = id ?: last.updateId
    last.top = top
    return if (same) emptyList() else listOf(VenueStreamMessage.Update(market.instrument, top))
  }
}

private fun OrderBookLevel?.sameAs(other: OrderBookLevel?): Boolean =
    if (this == null || other == null) this == other
    else price.compareTo(other.price) == 0 && size.compareTo(other.size) == 0

/**
 * One trade as it is pushed: spot's, numbered by [tradeId], or a futures product's aggregate of one
 * taker order's fills at one price, numbered by [aggregateId].
 */
@Serializable
internal data class BinanceTradeEvent(
    @SerialName("t") val tradeId: Long? = null,
    @SerialName("a") val aggregateId: Long? = null,
    @SerialName("p") val price: BigDecimal,
    @SerialName("q") val qty: BigDecimal,
    @SerialName("T") val time: Long,
    @SerialName("m") val isBuyerMaker: Boolean,
)

/**
 * Trades from spot's trade stream and from a futures product's aggregate trade stream, which is the
 * one it documents. Binance pushes only new trades, so a market's reset is its recent trades as
 * [recent] reads them, read once Binance has accepted the subscription: the same kind of trade the
 * stream pushes, numbered the same way. Binance numbers a market's trades upwards, so a trade that
 * is pushed and is not after the last one read is left out of the updates.
 */
internal class BinanceTradeStream(
    markets: List<VenueMarket>,
    private val clock: Clock,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** A market's recent trades, oldest first. */
    private val recent: suspend (VenueMarket) -> List<BinancePublicTrade>,
) : BinancePublicStream<List<Trade>>(markets, timeSource) {
  /** The number of the last trade sent of each market. A market not yet reset has none. */
  private val last = HashMap<Instrument, Long>()

  override fun streamOf(market: VenueMarket): String =
      if (market.product == BinanceProduct.spot) "${market.streamSymbol}@trade"
      else "${market.streamSymbol}@aggTrade"

  override suspend fun subscribed(
      markets: List<VenueMarket>
  ): List<VenueStreamMessage<List<Trade>>> =
      markets.together(recent).map { (market, trades) ->
        val now = clock.now()
        last[market.instrument] = trades.maxOfOrNull { it.id } ?: NONE
        VenueStreamMessage.Reset(market.instrument, trades.map { it.toTrade(now) })
      }

  override suspend fun pushed(
      market: VenueMarket,
      frame: JsonObject,
  ): List<VenueStreamMessage<List<Trade>>> {
    // What is pushed before the reset is read is in the read.
    val known = last[market.instrument] ?: return emptyList()
    val event = json.decodeFromJsonElement<BinanceTradeEvent>(frame)
    val id =
        (if (market.product == BinanceProduct.spot) event.tradeId else event.aggregateId)
            ?: throw IllegalArgumentException("A trade of Binance's has no number")
    if (id <= known) return emptyList()
    last[market.instrument] = id
    val trade =
        BinancePublicTrade(id, event.price, event.qty, event.time, event.isBuyerMaker)
            .toTrade(clock.now())
    return listOf(VenueStreamMessage.Update(market.instrument, listOf(trade)))
  }

  private companion object {
    const val NONE = -1L
  }
}

/** A symbol's 24 hour statistics as they are pushed. */
@Serializable
internal data class BinanceTickerEvent(
    @SerialName("c") val lastPrice: BigDecimal? = null,
    @SerialName("o") val openPrice: BigDecimal? = null,
    @SerialName("h") val highPrice: BigDecimal? = null,
    @SerialName("l") val lowPrice: BigDecimal? = null,
    /** The last trade before the window, which spot alone sends. */
    @SerialName("x") val prevClosePrice: BigDecimal? = null,
    /** The base asset's volume on spot and USDⓈ-M, and contracts on COIN-M. */
    @SerialName("v") val volume: BigDecimal? = null,
    /** The quote asset's volume on spot and USDⓈ-M, and the base asset's on COIN-M. */
    @SerialName("q") val otherVolume: BigDecimal? = null,
    @SerialName("C") val closeTime: Long? = null,
) {
  fun toTicker(market: VenueMarket): BinanceTicker {
    val inverse = market.contractDetails.contractType == ContractType.INVERSE
    return BinanceTicker(
        symbol = market.symbol,
        lastPrice = lastPrice,
        openPrice = openPrice,
        highPrice = highPrice,
        lowPrice = lowPrice,
        prevClosePrice = prevClosePrice,
        volume = volume,
        quoteVolume = otherVolume.takeIf { !inverse },
        baseVolume = otherVolume.takeIf { inverse },
        closeTime = closeTime,
    )
  }
}

/**
 * One observation from the ticker stream: the traded price or the statistics, as [convert] reads it
 * from a symbol's 24 hour ticker. Binance pushes a ticker when it changes, so a market's reset is
 * its ticker as [read] reads it once Binance has accepted the subscription. Both say when their
 * window closes, so a push that is not after the one read is left out, and a market is updated when
 * a ticker changes what [convert] reads and not whenever the ticker changes. A market Binance has
 * no ticker of yet is reset by its first push.
 */
internal class BinanceTickerStream<T : Any>(
    markets: List<VenueMarket>,
    private val clock: Clock,
    private val read: suspend (VenueMarket) -> BinanceTicker?,
    private val convert: (VenueMarket, BinanceTicker, receivedAt: Instant) -> T,
    timeSource: TimeSource = TimeSource.Monotonic,
) : BinancePublicStream<T>(markets, timeSource) {

  /** When the last ticker taken closes its window, and the value last sent, without its times. */
  private class Held(var closeTime: Long?, var sent: Any?)

  private val held = HashMap<Instrument, Held>()

  override fun streamOf(market: VenueMarket): String = "${market.streamSymbol}@ticker"

  override suspend fun subscribed(markets: List<VenueMarket>): List<VenueStreamMessage<T>> =
      markets.together(read).mapNotNull { (market, ticker) ->
        held[market.instrument] = Held(ticker?.closeTime, ticker?.let { said(market, it) })
        ticker?.let {
          VenueStreamMessage.Reset(market.instrument, convert(market, it, clock.now()))
        }
      }

  override suspend fun pushed(
      market: VenueMarket,
      frame: JsonObject,
  ): List<VenueStreamMessage<T>> {
    val last = held[market.instrument] ?: return emptyList()
    val ticker = json.decodeFromJsonElement<BinanceTickerEvent>(frame).toTicker(market)
    val closes = ticker.closeTime
    if (closes != null && last.closeTime?.let { closes <= it } == true) return emptyList()
    last.closeTime = closes ?: last.closeTime
    val said = said(market, ticker)
    val before = last.sent
    if (before == said) return emptyList()
    last.sent = said
    val value = convert(market, ticker, clock.now())
    return listOf(
        if (before == null) VenueStreamMessage.Reset(market.instrument, value)
        else VenueStreamMessage.Update(market.instrument, value))
  }

  /** The same value whenever it was seen, so that only what it says is compared. */
  private fun said(market: VenueMarket, ticker: BinanceTicker): Any =
      convert(market, ticker.copy(closeTime = null), Instant.DISTANT_PAST)
}

/** A futures symbol's mark price, index price and indicated funding as they are pushed. */
@Serializable
internal data class BinanceMarkPriceEvent(
    @SerialName("E") val eventTime: Long? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    @SerialName("p")
    val markPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    @SerialName("i")
    val indexPrice: BigDecimal? = null,
    /** Blank on a dated contract, which is not funded. */
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    @SerialName("r")
    val fundingRate: BigDecimal? = null,
    @SerialName("T") val nextFundingTime: Long? = null,
)

/**
 * One observation from the mark price stream: the mark price, the index price or the indicated
 * funding, as [convert] reads it. Binance pushes every symbol's each second whether it changed or
 * not, so a market is reset by its first push, and updated when a push changes what [convert]
 * reads.
 */
internal class BinanceMarkStream<T : Any>(
    markets: List<VenueMarket>,
    private val clock: Clock,
    private val convert: (BinancePremiumIndex, receivedAt: Instant) -> T,
    timeSource: TimeSource = TimeSource.Monotonic,
) : BinancePublicStream<T>(markets, timeSource) {
  /** The value last sent of each market, without its times. */
  private val sent = HashMap<Instrument, Any>()

  override fun streamOf(market: VenueMarket): String = "${market.streamSymbol}@markPrice@1s"

  override suspend fun pushed(
      market: VenueMarket,
      frame: JsonObject,
  ): List<VenueStreamMessage<T>> {
    val event = json.decodeFromJsonElement<BinanceMarkPriceEvent>(frame)
    val index =
        BinancePremiumIndex(
            symbol = market.symbol,
            markPrice = event.markPrice,
            indexPrice = event.indexPrice,
            lastFundingRate = event.fundingRate,
            nextFundingTime = event.nextFundingTime,
            time = event.eventTime,
        )
    val said: Any = convert(index.copy(time = null), Instant.DISTANT_PAST)
    val before = sent.put(market.instrument, said)
    if (before == said) return emptyList()
    val value = convert(index, clock.now())
    return listOf(
        if (before == null) VenueStreamMessage.Reset(market.instrument, value)
        else VenueStreamMessage.Update(market.instrument, value))
  }
}

/** A candle as it is pushed, inside its event. */
@Serializable
internal data class BinanceKlineEvent(@SerialName("k") val kline: Pushed) {
  @Serializable
  data class Pushed(
      @SerialName("t") val openTime: Long,
      @SerialName("o") val open: BigDecimal,
      @SerialName("h") val high: BigDecimal,
      @SerialName("l") val low: BigDecimal,
      @SerialName("c") val close: BigDecimal,
      @SerialName("v") val volume: BigDecimal? = null,
      @SerialName("q") val otherVolume: BigDecimal? = null,
      /** The symbol, where the candle is of one: an index candle is of a pair and names none. */
      @SerialName("s") val symbol: String? = null,
  ) {
    fun toKline() = BinanceKline(openTime, open, high, low, close, volume, otherVolume)
  }
}

/**
 * Candles of one [series] from Binance's kline streams, which push the candle now forming as it
 * changes, and once more as it closes. A market's reset is its recent candles as [recent] reads
 * them, ending with the one now forming, read once Binance has accepted the subscription; each push
 * after it is an update, of that candle or of the next. A market Binance has no candle of yet is
 * reset by its first push.
 *
 * Candles of trades are pushed on every product. Candles of the mark price, by symbol, and of the
 * index price, by pair and so for every market of the pair at once, are pushed on COIN-M.
 */
internal class BinanceKlineStream(
    markets: List<VenueMarket>,
    private val series: BinanceKlineSeries,
    private val interval: CandleInterval,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** A market's recent candles, oldest first and ending with the one now forming. */
    private val recent: suspend (VenueMarket) -> List<Candle>,
) : BinancePublicStream<List<Candle>>(markets, timeSource) {

  /** The newest candle sent of a market, null where none has been. */
  private class Forming(var candle: Candle?)

  /** A market is here once its recent candles have been read. */
  private val forming = HashMap<Instrument, Forming>()
  private val bySymbol = markets.associateBy { it.symbol }
  private val byPair = markets.groupBy { pairOf(it.symbol) }

  override fun streamOf(market: VenueMarket): String {
    val named = interval.toBinanceInterval()
    return when (series) {
      BinanceKlineSeries.TRADED -> "${market.streamSymbol}@kline_$named"
      BinanceKlineSeries.MARK -> "${market.streamSymbol}@markPriceKline_$named"
      BinanceKlineSeries.INDEX -> "${pairOf(market.symbol).lowercase()}@indexPriceKline_$named"
    }
  }

  override fun marketsOf(frame: JsonObject): List<VenueMarket> =
      when (series) {
        BinanceKlineSeries.TRADED -> super.marketsOf(frame)
        BinanceKlineSeries.MARK ->
            listOfNotNull(frame["k"].asObject()?.string("s")?.let { bySymbol[it] })
        BinanceKlineSeries.INDEX -> frame.string("ps")?.let { byPair[it] }.orEmpty()
      }

  override suspend fun subscribed(
      markets: List<VenueMarket>
  ): List<VenueStreamMessage<List<Candle>>> =
      markets.together(recent).mapNotNull { (market, candles) ->
        forming[market.instrument] = Forming(candles.lastOrNull())
        if (candles.isEmpty()) null else VenueStreamMessage.Reset(market.instrument, candles)
      }

  override suspend fun pushed(
      market: VenueMarket,
      frame: JsonObject,
  ): List<VenueStreamMessage<List<Candle>>> {
    // What is pushed before the recent candles are read is in them.
    val held = forming[market.instrument] ?: return emptyList()
    val candle =
        json
            .decodeFromJsonElement<BinanceKlineEvent>(frame)
            .kline
            .toKline()
            .toCandle(market, interval, series)
    val last = held.candle
    if (last != null && (candle.startAt < last.startAt || candle == last)) return emptyList()
    held.candle = candle
    return listOf(
        if (last == null) VenueStreamMessage.Reset(market.instrument, listOf(candle))
        else VenueStreamMessage.Update(market.instrument, listOf(candle)))
  }
}
