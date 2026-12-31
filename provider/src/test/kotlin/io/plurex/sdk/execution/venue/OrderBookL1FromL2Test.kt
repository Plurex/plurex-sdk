package io.plurex.sdk.execution.venue

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.Instrument
import java.math.BigDecimal
import kotlin.time.Instant
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class OrderBookL1FromL2Test {
  private val btc = Instrument.Perp("BTC", "USDT")
  private val eth = Instrument.Perp("ETH", "USDT")

  private fun level(price: String, size: String) =
      OrderBookLevel(BigDecimal(price), BigDecimal(size))

  private fun at(millis: Long) = Instant.fromEpochMilliseconds(millis)

  /**
   * The value of a book message at [time]. It was observed at that time and received five
   * milliseconds later.
   */
  private fun l2(
      time: Long,
      bids: List<OrderBookLevel> = emptyList(),
      asks: List<OrderBookLevel> = emptyList(),
  ) = OrderBookL2(bids, asks, at(time), at(time + 5))

  private fun l1(time: Long, bid: OrderBookLevel?, ask: OrderBookLevel?) =
      OrderBookL1(bid, ask, at(time), at(time + 5))

  private fun l1s(vararg messages: VenueStreamMessage<OrderBookL2>) = runBlocking {
    flowOf(*messages).toOrderBookL1s().toList()
  }

  private val twoEachSide =
      l2(
          time = 1,
          bids = listOf(level("100", "1"), level("99", "2")),
          asks = listOf(level("101", "3"), level("102", "4")),
      )

  @Test
  fun `the best bid and ask of a read is the top of the book, with the book's times`() {
    assertThat(twoEachSide.toOrderBookL1())
        .isEqualTo(l1(1, bid = level("100", "1"), ask = level("101", "3")))
  }

  @Test
  fun `a book with an empty side has no best on that side`() {
    assertThat(l2(1, asks = listOf(level("101", "3"))).toOrderBookL1())
        .isEqualTo(l1(1, bid = null, ask = level("101", "3")))
  }

  @Test
  fun `a reset of the book is a reset of its best bid and ask`() {
    val messages = l1s(VenueStreamMessage.Reset(btc, twoEachSide))

    assertThat(messages)
        .containsExactly(VenueStreamMessage.Reset(btc, l1(1, level("100", "1"), level("101", "3"))))
  }

  @Test
  fun `a change to the size or the price of the best is an update, with the change's times`() {
    val messages =
        l1s(
            VenueStreamMessage.Reset(btc, twoEachSide),
            VenueStreamMessage.Update(btc, l2(2, bids = listOf(level("100", "5")))),
            VenueStreamMessage.Update(btc, l2(3, asks = listOf(level("100.5", "1")))),
        )

    assertThat(messages.drop(1))
        .containsExactly(
            VenueStreamMessage.Update(btc, l1(2, level("100", "5"), level("101", "3"))),
            VenueStreamMessage.Update(btc, l1(3, level("100", "5"), level("100.5", "1"))),
        )
  }

  @Test
  fun `a change deeper in the book, or that leaves the best as it was, sends nothing`() {
    val messages =
        l1s(
            VenueStreamMessage.Reset(btc, twoEachSide),
            VenueStreamMessage.Update(btc, l2(2, bids = listOf(level("99", "7")))),
            VenueStreamMessage.Update(btc, l2(3, asks = listOf(level("103", "1")))),
            VenueStreamMessage.Update(btc, l2(4, bids = listOf(level("100", "1.0")))),
        )

    assertThat(messages.size).isEqualTo(1)
  }

  @Test
  fun `when the best is removed the next level is the best, and an emptied side has none`() {
    val messages =
        l1s(
            VenueStreamMessage.Reset(btc, twoEachSide),
            VenueStreamMessage.Update(btc, l2(2, bids = listOf(level("100", "0")))),
            VenueStreamMessage.Update(btc, l2(3, bids = listOf(level("99", "0")))),
        )

    assertThat(messages.drop(1))
        .containsExactly(
            VenueStreamMessage.Update(btc, l1(2, level("99", "2"), level("101", "3"))),
            VenueStreamMessage.Update(btc, l1(3, null, level("101", "3"))),
        )
  }

  @Test
  fun `a book that is reset again is reset again, though its best is the same`() {
    val messages =
        l1s(
            VenueStreamMessage.Reset(btc, twoEachSide),
            VenueStreamMessage.Update(btc, l2(2, bids = listOf(level("100.5", "1")))),
            VenueStreamMessage.Reset(btc, twoEachSide.copy(observedAt = at(3), receivedAt = at(8))),
            // The level that was added to the first book is gone, because the second reset replaced
            // that book.
            VenueStreamMessage.Update(btc, l2(4, bids = listOf(level("100.5", "0")))),
        )

    assertThat(messages.drop(2))
        .containsExactly(VenueStreamMessage.Reset(btc, l1(3, level("100", "1"), level("101", "3"))))
  }

  @Test
  fun `each market of the stream has its own book`() {
    val messages =
        l1s(
            VenueStreamMessage.Reset(btc, twoEachSide),
            VenueStreamMessage.Reset(
                eth, l2(2, bids = listOf(level("10", "1")), asks = listOf(level("11", "1")))),
            VenueStreamMessage.Update(eth, l2(3, bids = listOf(level("10", "0")))),
            VenueStreamMessage.Update(btc, l2(4, asks = listOf(level("101", "9")))),
        )

    assertThat(messages.drop(2))
        .containsExactly(
            VenueStreamMessage.Update(eth, l1(3, null, level("11", "1"))),
            VenueStreamMessage.Update(btc, l1(4, level("100", "1"), level("101", "9"))),
        )
  }

  @Test
  fun `an update that comes before any reset is taken as the book`() {
    val messages = l1s(VenueStreamMessage.Update(btc, twoEachSide))

    assertThat(messages)
        .containsExactly(VenueStreamMessage.Reset(btc, l1(1, level("100", "1"), level("101", "3"))))
  }
}
