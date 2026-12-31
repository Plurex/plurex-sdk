package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.Instrument
import java.math.BigDecimal
import java.util.TreeMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/*
 * Makes the best bid and ask from an order book, for a market whose venue does not give a best bid
 * and ask with sizes. The top of a book is exactly its best bid and ask, so nothing is estimated.
 * The market declares the read or the stream as emulated.
 */

/**
 * The best bid and ask of a whole book, as a read returns it or a reset carries it. They are its
 * first bid and its first ask, with the book's own times.
 */
fun OrderBookL2.toOrderBookL1(): OrderBookL1 =
    OrderBookL1(bids.firstOrNull(), asks.firstOrNull(), observedAt, receivedAt)

/**
 * Makes a stream of best bids and asks from a stream of books. It keeps only the book of each
 * market, and drops it when the flow ends.
 *
 * A market's best bid and ask is reset whenever its book is. It is updated only when a book change
 * alters the price or the size of the best bid or the best ask. A change deeper in the book sends
 * nothing. Each message carries the times of the book message it was made from.
 */
fun Flow<VenueStreamMessage<OrderBookL2>>.toOrderBookL1s(): Flow<VenueStreamMessage<OrderBookL1>> =
    flow {
      val books = HashMap<Instrument, Book>()
      collect { message ->
        val l2 = message.value
        val held = books[message.instrument]
        // An update normally follows a reset. If an update comes first, treat it as the whole book.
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

/** One market's book, after the resets and updates so far. */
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
