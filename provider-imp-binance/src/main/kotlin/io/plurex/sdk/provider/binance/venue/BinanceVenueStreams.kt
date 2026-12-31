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
 * Converts Binance's public streams to the venue's streams. Each sends a reset for every market,
 * followed by its updates.
 */

/** The market's name in a stream name, which is its symbol in lower case. */
private val VenueMarket.streamSymbol: String
  get() = symbol.lowercase()

/** The changes to a book since the previous event. Each changed level has its new total size. */
@Serializable
internal data class BinanceDepthEvent(
    @SerialName("E") val eventTime: Long? = null,
    @SerialName("T") val transactionTime: Long? = null,
    /** The IDs of the first and last updates in the event. */
    @SerialName("U") val first: Long,
    @SerialName("u") val last: Long,
    /** The ID of the last update in the previous event. Only the futures products send it. */
    @SerialName("pu") val previous: Long? = null,
    @SerialName("b") val bids: List<List<BigDecimal>> = emptyList(),
    @SerialName("a") val asks: List<List<BigDecimal>> = emptyList(),
)

/**
 * Order books built from Binance's diff depth stream. That stream sends each changed level with its
 * new total size, and never sends the full book. The reset of a market is therefore its book from
 * [read], which is called after Binance accepts the subscription. The events are then applied to
 * that book, using Binance's update IDs. A book has the ID of its last update, and an event has the
 * IDs of its first and last updates.
 * - On spot, the first event to apply must start at or before the update that comes next after the
 *   book. Each later event must start at the update that comes next after the previous event.
 * - On a futures product ([chained]), the first event to apply must span the book's last update, or
 *   name it as the update before the event. Each later event must name the last update of the
 *   previous event.
 *
 * An event that ends before the book's position is already included in it, and is ignored. If the
 * book is older than the first event, it is read again, because Binance's REST API can lag behind
 * its stream. After the first event is applied, a gap means that an update was missed. The book is
 * then wrong, so the stream ends with an error that says it lost its place.
 *
 * A book is read to [BINANCE_BOOK_READ_DEPTH] levels, but only [BINANCE_BOOK_STREAM_DEPTH] are
 * sent. Orders beyond the levels that were read are unknown until they change. If the levels being
 * sent reach beyond those that were read, the book is read again and the market is reset. The
 * stream therefore never sends a book with unknown levels missing.
 */
internal class BinanceBookStream(
    markets: List<VenueMarket>,
    private val clock: Clock,
    private val chained: Boolean,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Reads a market's book, to [BINANCE_BOOK_READ_DEPTH] levels. */
    private val read: suspend (VenueMarket) -> BinanceDepth,
) : BinancePublicStream<OrderBookL2>(markets, timeSource) {

  private inner class Book(val market: VenueMarket) {
    val translator = OrderBookL2Translator(market.instrument, BINANCE_BOOK_STREAM_DEPTH)

    /** The ID of the last update applied to this book. */
    var at = 0L

    /**
     * Whether an event has been applied since the book was read. Every later event must then follow
     * the one before it.
     */
    var joined = false

    /** The worst price that was read on each side. It is null if the whole side was read. */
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

    /** Whether the levels sent reach beyond the levels that were read, on either side. */
    fun pastWhatWasRead(): Boolean {
      val low = floor
      val high = ceiling
      return (low != null &&
          (toldBids.size < BINANCE_BOOK_STREAM_DEPTH || toldBids.first() < low)) ||
          (high != null && (toldAsks.size < BINANCE_BOOK_STREAM_DEPTH || toldAsks.last() > high))
    }

    /** Where [event] comes in relation to this book. */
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

  /** The book of each market. A market is added when its book has been read. */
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
    // A change pushed before the book was read is ignored. Either the book already includes it, or
    // the book will be read again.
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
          // The book is older than the stream, so it is read again until it reaches this event.
          val reach = if (chained) event.previous ?: (event.first - 1) else event.first - 1
          messages += readAgain(book, from = reach)
          readAgain = true
        }
      }
    }
  }

  /**
   * Reads the market's book again and returns it as a reset. The book must include update [from].
   * Binance's REST API can lag slightly behind its stream, so a book that is too old is read again
   * after a short wait.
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
 * The best levels of a book, sent in full by the partial depth stream. Spot sends the ID of the
 * last update as [lastUpdateId], and sends no time. A futures product uses the same format as for a
 * change to the book, and sends the ID as [last].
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
 * Best bids and asks from the partial depth stream. That stream pushes the full top levels of a
 * book, at most every 100 milliseconds and only when the book has changed.
 *
 * Binance also has a stream of only the best bid and ask, but it pushes every change as it happens.
 * That can be thousands of messages a second for a few of the busiest contracts, and each one
 * replaces the last. This class therefore uses the partial depth stream, which Binance itself
 * limits to a suitable rate, and does no throttling of its own.
 *
 * The reset of a market is its best bid and ask from [read], which is called after Binance accepts
 * the subscription. Both the read and the pushes have the ID of the book's last update. A push that
 * is not newer than the last known ID is ignored. A newer push is sent as an update if the best bid
 * or ask changed.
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
 * One trade from a stream. On spot it is a single trade with a [tradeId]. On a futures product it
 * combines the fills of one taker order at one price, and has an [aggregateId].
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
 * Trades from spot's trade stream, or from a futures product's aggregate trade stream, which is the
 * only one that Binance documents there.
 *
 * Binance pushes only new trades. The reset of a market is therefore its recent trades from
 * [recent], which is called after Binance accepts the subscription. They are the same kind of trade
 * as the stream pushes, with the same IDs. The IDs of a market's trades always increase, so a
 * pushed trade is ignored if its ID is not higher than the last one.
 */
internal class BinanceTradeStream(
    markets: List<VenueMarket>,
    private val clock: Clock,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Reads a market's recent trades, oldest first. */
    private val recent: suspend (VenueMarket) -> List<BinancePublicTrade>,
) : BinancePublicStream<List<Trade>>(markets, timeSource) {
  /**
   * The ID of the last trade sent for each market. A market that has not been reset is not in the
   * map.
   */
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
    // The reset will include any trade that is pushed before it is read.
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

/** A symbol's 24 hour statistics from the ticker stream. */
@Serializable
internal data class BinanceTickerEvent(
    @SerialName("c") val lastPrice: BigDecimal? = null,
    @SerialName("o") val openPrice: BigDecimal? = null,
    @SerialName("h") val highPrice: BigDecimal? = null,
    @SerialName("l") val lowPrice: BigDecimal? = null,
    /** The price of the last trade before the 24 hour window. Only spot sends it. */
    @SerialName("x") val prevClosePrice: BigDecimal? = null,
    /** The volume in the base asset on spot and USDⓈ-M, or in contracts on COIN-M. */
    @SerialName("v") val volume: BigDecimal? = null,
    /** The volume in the quote asset on spot and USDⓈ-M, or in the base asset on COIN-M. */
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
 * The traded price or the statistics from the ticker stream. [convert] takes one of them from a
 * symbol's 24 hour ticker.
 *
 * Binance pushes a ticker only when it changes. The reset of a market is therefore its ticker from
 * [read], which is called after Binance accepts the subscription. Every ticker has the time that
 * its window closes, so a push that is not newer than the last known ticker is ignored. An update
 * is sent only if the value from [convert] has changed. If Binance has no ticker for a market yet,
 * its first push becomes the reset.
 */
internal class BinanceTickerStream<T : Any>(
    markets: List<VenueMarket>,
    private val clock: Clock,
    private val read: suspend (VenueMarket) -> BinanceTicker?,
    private val convert: (VenueMarket, BinanceTicker, receivedAt: Instant) -> T,
    timeSource: TimeSource = TimeSource.Monotonic,
) : BinancePublicStream<T>(markets, timeSource) {

  /** The window close time of the last ticker used, and the last value sent, without its times. */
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

  /** The converted value with its times removed, so that a comparison ignores them. */
  private fun said(market: VenueMarket, ticker: BinanceTicker): Any =
      convert(market, ticker.copy(closeTime = null), Instant.DISTANT_PAST)
}

/**
 * A futures symbol's mark price, index price and indicative funding from the mark price stream.
 */
@Serializable
internal data class BinanceMarkPriceEvent(
    @SerialName("E") val eventTime: Long? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    @SerialName("p")
    val markPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    @SerialName("i")
    val indexPrice: BigDecimal? = null,
    /** Blank for a dated contract, which has no funding. */
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    @SerialName("r")
    val fundingRate: BigDecimal? = null,
    @SerialName("T") val nextFundingTime: Long? = null,
)

/**
 * The mark price, the index price or the indicative funding from the mark price stream. [convert]
 * takes one of them from each push. Binance pushes every symbol each second, even if nothing
 * changed. The first push for a market is therefore its reset, and a later push is sent as an
 * update only if the value from [convert] has changed.
 */
internal class BinanceMarkStream<T : Any>(
    markets: List<VenueMarket>,
    private val clock: Clock,
    private val convert: (BinancePremiumIndex, receivedAt: Instant) -> T,
    timeSource: TimeSource = TimeSource.Monotonic,
) : BinancePublicStream<T>(markets, timeSource) {
  /** The last value sent for each market, without its times. */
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

/** A candle from a stream, inside its event. */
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
      /** The symbol of the candle. An index candle belongs to a `pair`, so it has no symbol. */
      @SerialName("s") val symbol: String? = null,
  ) {
    fun toKline() = BinanceKline(openTime, open, high, low, close, volume, otherVolume)
  }
}

/**
 * Candles of one [series] from Binance's kline streams. These push the candle that is still forming
 * each time it changes, and once more when it closes.
 *
 * The reset of a market is its recent candles from [recent], which is called after Binance accepts
 * the subscription. The last of them is still forming. Each later push updates that candle or
 * starts the next one. If Binance has no candles for a market yet, its first push becomes the
 * reset.
 *
 * Candles of trades are pushed on every product. Candles of the mark price and of the index price
 * are pushed only on COIN-M. Mark price candles are pushed by symbol. Index price candles are
 * pushed by `pair`, so one push applies to every market of that pair.
 */
internal class BinanceKlineStream(
    markets: List<VenueMarket>,
    private val series: BinanceKlineSeries,
    private val interval: CandleInterval,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Reads a market's recent candles, oldest first. The last one is still forming. */
    private val recent: suspend (VenueMarket) -> List<Candle>,
) : BinancePublicStream<List<Candle>>(markets, timeSource) {

  /** The newest candle sent for a market, or null if none has been sent. */
  private class Forming(var candle: Candle?)

  /** The state of each market. A market is added when its recent candles have been read. */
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
    // The recent candles will include anything that is pushed before they are read.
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
