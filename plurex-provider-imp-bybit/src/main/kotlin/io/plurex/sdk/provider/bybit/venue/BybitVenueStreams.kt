package io.plurex.sdk.provider.bybit.venue

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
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
import io.plurex.sdk.provider.bybit.client.BybitV5BookPush
import io.plurex.sdk.provider.bybit.client.BybitV5KlinePush
import io.plurex.sdk.provider.bybit.client.BybitV5Ticker
import io.plurex.sdk.provider.bybit.client.BybitV5TradePush
import io.plurex.sdk.provider.bybit.client.bybitError
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/*
 * Bybit's public topics as a venue's streams: each a reset of every market, then its updates.
 */

private const val SNAPSHOT = "snapshot"
private const val DELTA = "delta"

/**
 * Books from the `orderbook.50` topic: Bybit sends a market's whole book when it is subscribed to,
 * which is its reset, and then the levels that changed, each with its new total size. It sends the
 * whole book again when it has had a fault of its own, and that is a reset too.
 *
 * Bybit numbers the messages of a market's book one after another. A change that does not carry the
 * number after the last was not preceded by the change that does, so the book held is no longer
 * Bybit's and the stream ends as having lost its place.
 */
internal class BybitBookStream(markets: List<VenueMarket>, private val clock: Clock) :
    BybitPublicStream<OrderBookL2>("orderbook.$BYBIT_BOOK_STREAM_DEPTH", markets) {

  private class Book(val translator: OrderBookL2Translator, var lastUpdate: Long? = null)

  private val books =
      markets.associate {
        it.instrument to Book(OrderBookL2Translator(it.instrument, BYBIT_BOOK_STREAM_DEPTH))
      }

  override suspend fun pushed(
      market: VenueMarket,
      text: String,
      frame: JsonObject,
  ): List<VenueStreamMessage<OrderBookL2>> {
    val push = json.decodeFromString<BybitV5BookPush>(text)
    val book = books.getValue(market.instrument)
    val levels = push.data.toOrderBookL2(bookTime(push.cts, push.ts), clock.now())
    val update = push.data.u
    return when (push.type) {
      SNAPSHOT -> listOf(book.translator.snapshot(levels)).also { book.lastUpdate = update }
      DELTA -> {
        val last = book.lastUpdate
        if (last != null && update != last + 1)
            throw lostPlace(
                market.instrument,
                "Bybit's order book went from update $last to update $update, out of sequence")
        listOfNotNull(book.translator.absoluteDeltas(levels)).also { book.lastUpdate = update }
      }
      else -> throw unknownPush(market, push.type)
    }
  }
}

/**
 * Best bids and asks from the `orderbook.1` topic, which is a book of one level with the size at
 * each side. Bybit sends it whole every time, and again every three seconds while nothing changes,
 * so a market is reset by the first and updated by each one after that differs from the last.
 */
internal class BybitTopStream(markets: List<VenueMarket>, private val clock: Clock) :
    BybitPublicStream<OrderBookL1>("orderbook.1", markets) {
  private val tops = HashMap<Instrument, OrderBookL1>()

  override suspend fun pushed(
      market: VenueMarket,
      text: String,
      frame: JsonObject,
  ): List<VenueStreamMessage<OrderBookL1>> {
    val push = json.decodeFromString<BybitV5BookPush>(text)
    if (push.type != SNAPSHOT) throw unknownPush(market, push.type)
    val top = push.data.toOrderBookL1(bookTime(push.cts, push.ts), clock.now())
    val last = tops.put(market.instrument, top)
    return when {
      last == null -> listOf(VenueStreamMessage.Reset(market.instrument, top))
      top.bid.sameAs(last.bid) && top.ask.sameAs(last.ask) -> emptyList()
      else -> listOf(VenueStreamMessage.Update(market.instrument, top))
    }
  }
}

private fun OrderBookLevel?.sameAs(other: OrderBookLevel?): Boolean =
    if (this == null || other == null) this == other
    else price.compareTo(other.price) == 0 && size.compareTo(other.size) == 0

/**
 * Trades from the `publicTrade` topic. Bybit pushes only new trades, so a market's reset is its
 * recent trades as [recent] reads them, read once Bybit has accepted the subscription. A trade that
 * is pushed and was in that read is left out of the updates, by its ID; one that fell between the
 * read and the first push is in neither.
 */
internal class BybitTradeStream(
    markets: List<VenueMarket>,
    private val clock: Clock,
    /** A market's recent trades, oldest first. */
    private val recent: suspend (VenueMarket) -> List<Trade>,
) : BybitPublicStream<List<Trade>>("publicTrade", markets) {
  /** The IDs of the trades each market was reset with. A market not yet reset has none. */
  private val reset = HashMap<Instrument, Set<String?>>()

  override suspend fun subscribed(
      markets: List<VenueMarket>
  ): List<VenueStreamMessage<List<Trade>>> =
      markets.together(recent).map { (market, trades) ->
        reset[market.instrument] = trades.mapTo(HashSet()) { it.id }
        VenueStreamMessage.Reset(market.instrument, trades)
      }

  override suspend fun pushed(
      market: VenueMarket,
      text: String,
      frame: JsonObject,
  ): List<VenueStreamMessage<List<Trade>>> {
    // What is pushed before the reset is read is in the read, or is not promised.
    val known = reset[market.instrument] ?: return emptyList()
    val now = clock.now()
    val trades =
        json
            .decodeFromString<BybitV5TradePush>(text)
            .data
            .map { it.toTrade(now) }
            .filter { it.id !in known }
            .sortedBy { it.observedAt }
    return if (trades.isEmpty()) emptyList()
    else listOf(VenueStreamMessage.Update(market.instrument, trades))
  }
}

/**
 * One observation from the `tickers` topic: a price of one kind, the statistics, the indicative
 * funding or the open interest, as [convert] reads it from a market's whole ticker.
 *
 * Bybit sends a market's whole ticker when it is subscribed to. A spot ticker is sent whole every
 * time; a contract's is followed by only the fields that changed, which are laid over the ticker
 * held here, so that every value sent is a whole one. A market is reset by its first ticker, and
 * updated when a ticker changes what [convert] reads and not whenever the ticker changes.
 */
internal class BybitTickerStream<T : Any>(
    markets: List<VenueMarket>,
    private val clock: Clock,
    private val convert:
        (VenueMarket, BybitV5Ticker, observedAt: Instant?, receivedAt: Instant) -> T,
) : BybitPublicStream<T>("tickers", markets) {

  /** A market's whole ticker as Bybit sent it, and the value last sent of it, without its times. */
  private class Held(var ticker: JsonObject, var sent: Any)

  private val held = HashMap<Instrument, Held>()

  override suspend fun pushed(
      market: VenueMarket,
      text: String,
      frame: JsonObject,
  ): List<VenueStreamMessage<T>> {
    val data =
        frame["data"] as? JsonObject
            ?: throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "A ticker from Bybit has no fields")
    val before = held[market.instrument]
    val whole =
        when (frame.string("type")) {
          DELTA ->
              JsonObject(
                  (before
                          ?: throw lostPlace(
                              market.instrument,
                              "a delta to Bybit's ticker came before its snapshot"))
                      .ticker + data)
          else -> data
        }
    val ticker = json.decodeFromJsonElement<BybitV5Ticker>(whole)
    val observedAt = frame.long("ts")?.let { Instant.fromEpochMilliseconds(it) }
    val value = convert(market, ticker, observedAt, clock.now())
    // The same value whenever it was seen, so that only what it says is compared.
    val said = convert(market, ticker, null, Instant.DISTANT_PAST)
    if (before == null) {
      held[market.instrument] = Held(whole, said)
      return listOf(VenueStreamMessage.Reset(market.instrument, value))
    }
    before.ticker = whole
    if (before.sent == said) return emptyList()
    before.sent = said
    return listOf(VenueStreamMessage.Update(market.instrument, value))
  }
}

/**
 * Candles of trades from the `kline.<interval>` topic, which pushes the candle now forming as it
 * changes, and each candle once more as it closes. A market's reset is its recent candles as
 * [recent] reads them, ending with the one now forming, read once Bybit has accepted the
 * subscription; each push after it is an update, of that candle or of the next. A market Bybit has
 * no candle of yet is reset by its first push.
 */
internal class BybitKlineStream(
    markets: List<VenueMarket>,
    private val interval: CandleInterval,
    /** A market's recent candles, oldest first and ending with the one now forming. */
    private val recent: suspend (VenueMarket) -> List<Candle>,
) : BybitPublicStream<List<Candle>>("kline.${interval.toBybitInterval()}", markets) {

  /** The newest candle sent of a market, null where none has been. */
  private class Forming(var candle: Candle?)

  /** A market is here once its recent candles have been read. */
  private val forming = HashMap<Instrument, Forming>()

  override suspend fun subscribed(
      markets: List<VenueMarket>
  ): List<VenueStreamMessage<List<Candle>>> =
      markets.together(recent).mapNotNull { (market, candles) ->
        forming[market.instrument] = Forming(candles.lastOrNull())
        if (candles.isEmpty()) null else VenueStreamMessage.Reset(market.instrument, candles)
      }

  override suspend fun pushed(
      market: VenueMarket,
      text: String,
      frame: JsonObject,
  ): List<VenueStreamMessage<List<Candle>>> {
    // What is pushed before the recent candles are read is in them.
    val held = forming[market.instrument] ?: return emptyList()
    val messages = mutableListOf<VenueStreamMessage<List<Candle>>>()
    val pushed =
        json
            .decodeFromString<BybitV5KlinePush>(text)
            .data
            .sortedBy { it.start }
            .map { it.toKline().toCandle(market, interval) }
    for (candle in pushed) {
      val last = held.candle
      if (last != null && (candle.startAt < last.startAt || candle == last)) continue
      held.candle = candle
      messages +=
          if (last == null) VenueStreamMessage.Reset(market.instrument, listOf(candle))
          else VenueStreamMessage.Update(market.instrument, listOf(candle))
    }
    return messages
  }
}

/** [read] of each of these markets, all at once, each with its market and in their order. */
private suspend fun <R> List<VenueMarket>.together(
    read: suspend (VenueMarket) -> R
): List<Pair<VenueMarket, R>> = coroutineScope {
  map { market -> async { market to read(market) } }.awaitAll()
}

private fun unknownPush(market: VenueMarket, type: String) =
    bybitError(
        ErrorCodes.UPSTREAM_FAILURE,
        "Bybit pushed a '$type' for ${market.instrument.name()}, which is neither a " +
            "snapshot nor a delta")
