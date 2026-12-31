package io.plurex.sdk.provider.valr.venue

import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookL2Translator
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import io.plurex.sdk.provider.valr.client.ValrTradeStreamMessage
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/*
 * Converts the messages of one trade socket into one venue stream. The state of each market belongs
 * to one collection of the stream, and is lost when that ends.
 */

/**
 * The books of a socket that is subscribed to `AGGREGATED_ORDERBOOK_UPDATE`. VALR sends a pair's
 * whole book when the pair is subscribed to, and again at each change. The first book is the
 * market's reset. Each later one becomes an update with the levels that differ from the previous
 * book.
 */
internal fun Flow<ValrTradeStreamMessage>.toOrderBookL2s(
    clock: Clock
): Flow<VenueStreamMessage<OrderBookL2>> = flow {
  val books = mutableMapOf<Instrument, OrderBookL2Translator>()
  collect { message ->
    if (message is ValrTradeStreamMessage.OrderBook)
        books
            .getOrPut(message.pair) { OrderBookL2Translator(message.pair, VALR_BOOK_DEPTH) }
            .wholeBook(message.book.toOrderBookL2(clock.now()))
            ?.let { emit(it) }
  }
}

/**
 * The trades of a socket that is subscribed to `NEW_TRADE`. VALR sends no past trades on the
 * socket. A market's reset is therefore its recent trades, which [recent] reads once VALR has
 * accepted the subscription. Each later trade is an update.
 *
 * A trade that happens between the subscription and the read arrives twice, but is sent only once.
 * A trade from the socket is skipped if it is in the reset, or if it is older than the newest trade
 * there.
 */
internal fun Flow<ValrTradeStreamMessage>.toTrades(
    clock: Clock,
    recent: suspend (Instrument) -> List<Trade>,
): Flow<VenueStreamMessage<List<Trade>>> = flow {
  val resets = mutableMapOf<Instrument, List<Trade>>()
  collect { message ->
    when (message) {
      is ValrTradeStreamMessage.Subscribed -> {
        val trades = recent(message.pair)
        resets[message.pair] = trades
        emit(VenueStreamMessage.Reset(message.pair, trades))
      }
      is ValrTradeStreamMessage.NewTrade -> {
        // A trade that arrives before the reset is skipped, because the reset is read later and
        // includes it.
        val reset = resets[message.pair] ?: return@collect
        val trade = message.trade.toTrade(clock.now())
        if (!reset.holds(trade)) emit(VenueStreamMessage.Update(message.pair, listOf(trade)))
      }
      else -> Unit
    }
  }
}

/** Whether [trade] is in this list or is older than its newest trade. The list is oldest first. */
private fun List<Trade>.holds(trade: Trade): Boolean {
  val newest = lastOrNull()?.observedAt ?: return false
  return trade.observedAt < newest || any { it.id == trade.id }
}

/**
 * One kind of data from a socket that is subscribed to `MARKET_SUMMARY_UPDATE`. [read] takes it
 * from a pair's summary. VALR sends the whole summary when the pair is subscribed to, which is the
 * market's reset. It sends the whole summary again whenever anything in it changes, most often the
 * best bid or ask. An update is sent only if [same] shows that the data read from it has changed.
 */
internal fun <T : Any> Flow<ValrTradeStreamMessage>.toObservations(
    clock: Clock,
    same: (T, T) -> Boolean,
    read: (ValrMarketSummary, receivedAt: Instant) -> T,
): Flow<VenueStreamMessage<T>> = flow {
  val told = mutableMapOf<Instrument, T>()
  collect { message ->
    if (message is ValrTradeStreamMessage.MarketSummary) {
      val now = read(message.summary, clock.now())
      val before = told.put(message.pair, now)
      when {
        before == null -> emit(VenueStreamMessage.Reset(message.pair, now))
        !same(before, now) -> emit(VenueStreamMessage.Update(message.pair, now))
        // Keeps the value that was last sent, with its time.
        else -> told[message.pair] = before
      }
    }
  }
}
