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
 * One trade socket's messages as one stream of the venue. What each holds of a market is held for
 * the one collection, and is gone with it.
 */

/**
 * The books of a socket subscribed to `AGGREGATED_ORDERBOOK_UPDATE`. VALR sends a pair's book whole
 * as it is subscribed to and whole again at each change, so the first is the market's reset and
 * each one after is told as the levels that differ from the one before.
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
 * The trades of a socket subscribed to `NEW_TRADE`. VALR sends nothing of a pair's past, so a
 * market's reset is its recent trades, read with [recent] once VALR has taken its subscription, and
 * each trade after is an update.
 *
 * A trade that happens between the subscription and the read is in both, and is told once: one the
 * socket sends is passed over when it is one of the reset's own, or older than the newest of them.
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
        // One that comes before the reset is in the reset, which is read after it.
        val reset = resets[message.pair] ?: return@collect
        val trade = message.trade.toTrade(clock.now())
        if (!reset.holds(trade)) emit(VenueStreamMessage.Update(message.pair, listOf(trade)))
      }
      else -> Unit
    }
  }
}

/** Whether [trade] is one of these, which are oldest first, or is older than the newest of them. */
private fun List<Trade>.holds(trade: Trade): Boolean {
  val newest = lastOrNull()?.observedAt ?: return false
  return trade.observedAt < newest || any { it.id == trade.id }
}

/**
 * One observation of a socket subscribed to `MARKET_SUMMARY_UPDATE`: what [read] takes from a
 * pair's summary. VALR sends the summary whole as the pair is subscribed to, which is the market's
 * reset, and whole again whenever anything in it changes, most often its best bid or ask. An update
 * is sent only when what this observation reads has changed, which [same] says of two readings.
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
        // The time of what was told stays that of the reading that was sent.
        else -> told[message.pair] = before
      }
    }
  }
}
