package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.Instrument
import java.math.BigDecimal
import java.util.TreeMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/*
 * The best bid and ask made from a book, for a market whose venue has no best bid and ask with
 * sizes of its own. The top of a book is exactly its best bid and ask, so nothing is estimated, and
 * the market declares the read or the stream as emulated.
 */

/**
 * The best bid and ask of a whole book, as a read returns it or a reset carries it: its first bid
 * and its first ask, with the book's own times.
 */
fun OrderBookL2.toOrderBookL1(): OrderBookL1 =
    OrderBookL1(bids.firstOrNull(), asks.firstOrNull(), observedAt, receivedAt)

/**
 * A stream of best bids and asks made from a stream of books. It keeps the book of each market, and
 * that is all it keeps: it is gone with the flow.
 *
 * A market's best bid and ask is reset whenever its book is, and updated only when a change to the
 * book changed the best bid or the best ask, in price or in size. A change deeper in the book sends
 * nothing. Each message carries the times of the book message it was made from.
 */
fun Flow<VenueStreamMessage<OrderBookL2>>.toOrderBookL1s(): Flow<VenueStreamMessage<OrderBookL1>> =
    flow {
      val books = HashMap<Instrument, Book>()
      collect { message ->
        val l2 = message.value
        val held = books[message.instrument]
        // An update is to a book that was reset, so one that comes first is taken as the book.
        if (message is VenueStreamMessage.Reset || held == null) {
          val book = Book().also { books[message.instrument] = it }
          book.apply(l2)
          emit(VenueStreamMessage.Reset(message.instrument, book.top(l2)))
        } else {
          val before = held.top(l2)
          held.apply(l2)
          val after = held.top(l2)
          if (!after.bid.sameAs(before.bid) || !after.ask.sameAs(before.ask))
              emit(VenueStreamMessage.Update(message.instrument, after))
        }
      }
    }

/** One market's book, as its resets and updates leave it. */
private class Book {
  private val bids = TreeMap<BigDecimal, OrderBookLevel>(Comparator.reverseOrder())
  private val asks = TreeMap<BigDecimal, OrderBookLevel>()

  fun apply(levels: OrderBookL2) {
    bids.apply(levels.bids)
    asks.apply(levels.asks)
  }

  /** The best bid and ask now, with the times of [from]. */
  fun top(from: OrderBookL2) =
      OrderBookL1(
          bids.firstEntry()?.value, asks.firstEntry()?.value, from.observedAt, from.receivedAt)

  private fun TreeMap<BigDecimal, OrderBookLevel>.apply(levels: List<OrderBookLevel>) {
    for (level in levels) {
      if (level.size.signum() > 0) this[level.price] = level else remove(level.price)
    }
  }
}

private fun OrderBookLevel?.sameAs(other: OrderBookLevel?): Boolean =
    if (this == null || other == null) this == other
    else price.compareTo(other.price) == 0 && size.compareTo(other.size) == 0
