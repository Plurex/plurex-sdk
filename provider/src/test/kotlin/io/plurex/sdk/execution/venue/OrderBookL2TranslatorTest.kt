package io.plurex.sdk.execution.venue

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import java.math.BigDecimal
import kotlin.time.Instant
import org.junit.jupiter.api.Test

class OrderBookL2TranslatorTest {
  private val instrument = Instrument.Perp("BTC", "USDT")
  private val observedAt = Instant.fromEpochMilliseconds(1_000)
  private val receivedAt = Instant.fromEpochMilliseconds(1_005)

  private fun level(price: String, size: String) =
      OrderBookLevel(BigDecimal(price), BigDecimal(size))

  private fun by(price: String, change: String) =
      OrderBookSizeChange(BigDecimal(price), BigDecimal(change))

  private fun book(
      bids: List<OrderBookLevel> = emptyList(),
      asks: List<OrderBookLevel> = emptyList(),
  ) = OrderBookL2(bids, asks, observedAt, receivedAt)

  private fun reset(bids: List<OrderBookLevel>, asks: List<OrderBookLevel>) =
      VenueStreamMessage.Reset(instrument, book(bids, asks))

  private fun update(
      bids: List<OrderBookLevel> = emptyList(),
      asks: List<OrderBookLevel> = emptyList(),
  ) = VenueStreamMessage.Update(instrument, book(bids, asks))

  private fun translator(depth: Int? = null) = OrderBookL2Translator(instrument, depth)

  private fun OrderBookL2Translator.relative(
      bids: List<OrderBookSizeChange> = emptyList(),
      asks: List<OrderBookSizeChange> = emptyList(),
  ) = relativeDeltas(bids, asks, observedAt, receivedAt)

  private fun lost(call: () -> Any?): ExecutionHostException? =
      runCatching(call).exceptionOrNull() as? ExecutionHostException

  /** Bids 100, 99, 98 and asks 101, 102, 103, each of size one, given out of order. */
  private val threeEachSide =
      book(
          bids = listOf(level("98", "1"), level("100", "1"), level("99", "1")),
          asks = listOf(level("103", "1"), level("101", "1"), level("102", "1")),
      )

  // A snapshot.

  @Test
  fun `a snapshot is a reset of the whole book, bids from the highest and asks from the lowest`() {
    val message = translator().snapshot(threeEachSide)

    assertThat(message)
        .isEqualTo(
            reset(
                bids = listOf(level("100", "1"), level("99", "1"), level("98", "1")),
                asks = listOf(level("101", "1"), level("102", "1"), level("103", "1")),
            ))
  }

  @Test
  fun `a snapshot keeps the times it was given, and a level with no size is not in it`() {
    val message =
        translator()
            .snapshot(
                OrderBookL2(
                    bids = listOf(level("100", "1"), level("99", "0")),
                    asks = emptyList(),
                    observedAt = null,
                    receivedAt = receivedAt,
                ))

    assertThat(message.value)
        .isEqualTo(OrderBookL2(listOf(level("100", "1")), emptyList(), null, receivedAt))
  }

  @Test
  fun `a second snapshot replaces the book, and is a reset again`() {
    val translator = translator()
    translator.snapshot(threeEachSide)

    val again =
        translator.snapshot(book(bids = listOf(level("90", "2")), asks = listOf(level("95", "2"))))
    val after = translator.absoluteDeltas(book(bids = listOf(level("100", "0"))))

    assertThat(again).isEqualTo(reset(listOf(level("90", "2")), listOf(level("95", "2"))))
    // The level from the first book is already gone, so removing it changes nothing.
    assertThat(after).isNull()
  }

  // Absolute deltas.

  @Test
  fun `absolute deltas are an update of the levels that were added, changed and removed`() {
    val translator = translator()
    translator.snapshot(threeEachSide)

    val message =
        translator.absoluteDeltas(
            book(
                bids = listOf(level("97", "2"), level("100", "0.5")),
                asks = listOf(level("101", "0"), level("104", "1.5")),
            ))

    assertThat(message)
        .isEqualTo(
            update(
                bids = listOf(level("100", "0.5"), level("97", "2")),
                asks = listOf(level("101", "0"), level("104", "1.5")),
            ))
  }

  @Test
  fun `a delta that says what the book already says is no update`() {
    val translator = translator()
    translator.snapshot(threeEachSide)

    val message =
        translator.absoluteDeltas(
            book(bids = listOf(level("100", "1.0"), level("50", "0")), asks = emptyList()))

    assertThat(message).isNull()
  }

  @Test
  fun `one price written two ways is one level`() {
    val translator = translator()
    translator.snapshot(
        book(bids = listOf(level("100.0", "1")), asks = listOf(level("101.0", "1"))))

    val changed = translator.absoluteDeltas(book(bids = listOf(level("100.00", "2"))))
    val removed = translator.absoluteDeltas(book(bids = listOf(level("100", "0"))))

    assertThat(changed).isEqualTo(update(bids = listOf(level("100.00", "2"))))
    assertThat(removed).isEqualTo(update(bids = listOf(level("100.00", "0"))))
  }

  @Test
  fun `a book that starts empty is filled by its deltas`() {
    val translator = translator()
    translator.snapshot(book())

    val message =
        translator.absoluteDeltas(
            book(bids = listOf(level("100", "1")), asks = listOf(level("101", "1"))))

    assertThat(message).isEqualTo(update(listOf(level("100", "1")), listOf(level("101", "1"))))
  }

  @Test
  fun `a best bid that moves up through asks the same delta removes does not cross`() {
    val translator = translator()
    translator.snapshot(threeEachSide)

    val message =
        translator.absoluteDeltas(
            book(bids = listOf(level("101.5", "1")), asks = listOf(level("101", "0"))))

    assertThat(message)
        .isEqualTo(update(bids = listOf(level("101.5", "1")), asks = listOf(level("101", "0"))))
  }

  // A change that arrives before there is a book.

  @Test
  fun `a delta before any book loses the stream its place`() {
    val absolute = lost { translator().absoluteDeltas(book(bids = listOf(level("100", "1")))) }
    val relative = lost { translator().relative(bids = listOf(by("100", "1"))) }

    assertThat(absolute?.error?.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(relative?.error?.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(absolute?.error?.message.orEmpty()).contains("BTC-USDT-PERP")
  }

  // A crossed book is repaired. The level in a change is newer than the levels it meets.

  @Test
  fun `a bid at or above asks that were not removed removes them, and says so`() {
    val above = translator().also { it.snapshot(threeEachSide) }
    val level = translator().also { it.snapshot(threeEachSide) }

    val crossed = above.absoluteDeltas(book(bids = listOf(level("102.5", "1"))))
    val locked = level.absoluteDeltas(book(bids = listOf(level("101", "1"))))

    assertThat(crossed)
        .isEqualTo(
            update(
                bids = listOf(level("102.5", "1")),
                asks = listOf(level("101", "0"), level("102", "0"))))
    assertThat(locked)
        .isEqualTo(update(bids = listOf(level("101", "1")), asks = listOf(level("101", "0"))))
  }

  @Test
  fun `an ask at or below bids that were not removed removes them, and says so`() {
    val translator = translator()
    translator.snapshot(threeEachSide)

    val crossed = translator.absoluteDeltas(book(asks = listOf(level("99", "1"))))

    assertThat(crossed)
        .isEqualTo(
            update(
                bids = listOf(level("100", "0"), level("99", "0")),
                asks = listOf(level("99", "1"))))
  }

  @Test
  fun `a bid and an ask that cross each other in one delta are both removed`() {
    val translator = translator()
    translator.snapshot(book(bids = listOf(level("100", "1")), asks = listOf(level("105", "1"))))

    val crossed =
        translator.absoluteDeltas(
            book(bids = listOf(level("103", "1")), asks = listOf(level("102", "1"))))
    val after = translator.absoluteDeltas(book(bids = listOf(level("100", "2"))))

    // The old bid at 100 is below the new ask at 102, so they do not cross and the bid stays. The
    // old ask at 105 stays for the same reason.
    assertThat(crossed).isNull()
    assertThat(after).isEqualTo(update(bids = listOf(level("100", "2"))))
  }

  @Test
  fun `relative deltas that cross remove what they meet`() {
    val translator = translator()
    translator.snapshot(threeEachSide)

    val crossed = translator.relative(bids = listOf(by("102", "1")))

    assertThat(crossed)
        .isEqualTo(
            update(
                bids = listOf(level("102", "1")),
                asks = listOf(level("101", "0"), level("102", "0"))))
  }

  @Test
  fun `a healed book takes the changes that follow`() {
    val translator = translator()
    translator.snapshot(threeEachSide)
    translator.absoluteDeltas(book(bids = listOf(level("101.5", "1"))))

    val after = translator.absoluteDeltas(book(asks = listOf(level("102", "3"))))
    val whole = translator.snapshot(threeEachSide)

    assertThat(after).isEqualTo(update(asks = listOf(level("102", "3"))))
    assertThat(whole.value.asks.first()).isEqualTo(level("101", "1"))
  }

  @Test
  fun `within a depth, healing tells the levels that come into it`() {
    val translator = translator(depth = 2)
    translator.snapshot(threeEachSide)

    val crossed = translator.absoluteDeltas(book(bids = listOf(level("101", "1"))))

    assertThat(crossed)
        .isEqualTo(
            update(
                bids = listOf(level("101", "1"), level("99", "0")),
                asks = listOf(level("101", "0"), level("103", "1"))))
  }

  // Relative deltas.

  @Test
  fun `relative deltas are an update of each changed level with its new total size`() {
    val translator = translator()
    translator.snapshot(
        book(
            bids = listOf(level("100", "1"), level("99", "2")),
            asks = listOf(level("101", "1"), level("102", "2")),
        ))

    val message =
        translator.relative(
            bids = listOf(by("100", "0.5"), by("99", "-2"), by("98", "3")),
            asks = listOf(by("101", "-0.4"), by("102", "-5")),
        )

    assertThat(message)
        .isEqualTo(
            update(
                bids = listOf(level("100", "1.5"), level("99", "0"), level("98", "3")),
                asks = listOf(level("101", "0.6"), level("102", "0")),
            ))
  }

  @Test
  fun `relative deltas to one price add up within a message and across messages`() {
    val translator = translator()
    translator.snapshot(book(bids = listOf(level("100", "1")), asks = listOf(level("101", "1"))))

    val first = translator.relative(bids = listOf(by("100", "1"), by("100", "2")))
    val second = translator.relative(bids = listOf(by("100", "-0.5")))

    assertThat(first).isEqualTo(update(bids = listOf(level("100", "4"))))
    assertThat(second).isEqualTo(update(bids = listOf(level("100", "3.5"))))
  }

  @Test
  fun `a relative delta of nothing, or that takes from a level that is not there, is no update`() {
    val translator = translator()
    translator.snapshot(book(bids = listOf(level("100", "1")), asks = listOf(level("101", "1"))))

    assertThat(translator.relative(bids = listOf(by("100", "0")))).isNull()
    assertThat(translator.relative(bids = listOf(by("99", "-1")))).isNull()
    assertThat(translator.relative(bids = listOf(by("100", "1"), by("100", "-1")))).isNull()
  }

  @Test
  fun `a snapshot between relative deltas is a reset, and the deltas after it are to that book`() {
    val translator = translator()
    translator.snapshot(book(bids = listOf(level("100", "1")), asks = listOf(level("101", "1"))))
    translator.relative(bids = listOf(by("100", "4")))

    val again =
        translator.snapshot(
            book(bids = listOf(level("100", "2")), asks = listOf(level("101", "1"))))
    val after = translator.relative(bids = listOf(by("100", "1")))

    assertThat(again).isEqualTo(reset(listOf(level("100", "2")), listOf(level("101", "1"))))
    assertThat(after).isEqualTo(update(bids = listOf(level("100", "3"))))
  }

  // The whole book every time.

  @Test
  fun `the first whole book is a reset`() {
    val message = translator().wholeBook(threeEachSide)

    assertThat(message)
        .isEqualTo(
            reset(
                bids = listOf(level("100", "1"), level("99", "1"), level("98", "1")),
                asks = listOf(level("101", "1"), level("102", "1"), level("103", "1")),
            ))
  }

  @Test
  fun `the same whole book again is no update`() {
    val translator = translator()
    translator.wholeBook(threeEachSide)

    assertThat(translator.wholeBook(threeEachSide)).isNull()
    assertThat(translator.wholeBook(threeEachSide.copy(bids = threeEachSide.bids.reversed())))
        .isNull()
  }

  @Test
  fun `a whole book is an update of the levels that differ from the one before`() {
    val translator = translator()
    translator.wholeBook(
        book(
            bids = listOf(level("100", "1"), level("99", "1")),
            asks = listOf(level("101", "1"), level("102", "1")),
        ))

    val message =
        translator.wholeBook(
            book(
                bids = listOf(level("100", "2"), level("98", "1")),
                asks = listOf(level("101", "1"), level("102", "0.5"), level("103", "1")),
            ))

    assertThat(message)
        .isEqualTo(
            update(
                bids = listOf(level("100", "2"), level("99", "0"), level("98", "1")),
                asks = listOf(level("102", "0.5"), level("103", "1")),
            ))
  }

  @Test
  fun `whole books in turn are each compared with the one before`() {
    val translator = translator()
    translator.wholeBook(book(asks = listOf(level("101", "1"))))

    val second = translator.wholeBook(book(asks = listOf(level("101", "1"), level("102", "1"))))
    val third = translator.wholeBook(book(asks = listOf(level("102", "1"))))
    val fourth = translator.wholeBook(book())

    assertThat(second).isEqualTo(update(asks = listOf(level("102", "1"))))
    assertThat(third).isEqualTo(update(asks = listOf(level("101", "0"))))
    assertThat(fourth).isEqualTo(update(asks = listOf(level("102", "0"))))
  }

  @Test
  fun `a whole book is taken as the exchange gives it, crossed or not`() {
    val translator = translator()
    translator.wholeBook(book(bids = listOf(level("100", "1")), asks = listOf(level("101", "1"))))

    val message =
        translator.wholeBook(
            book(bids = listOf(level("101", "1")), asks = listOf(level("101", "1"))))

    assertThat(message).isEqualTo(update(bids = listOf(level("101", "1"), level("100", "0"))))
  }

  // A depth.

  @Test
  fun `with a depth, a reset is the best levels to that depth`() {
    val message = translator(depth = 2).snapshot(threeEachSide)

    assertThat(message)
        .isEqualTo(
            reset(
                bids = listOf(level("100", "1"), level("99", "1")),
                asks = listOf(level("101", "1"), level("102", "1")),
            ))
  }

  @Test
  fun `a change beyond the depth is never mentioned`() {
    val translator = translator(depth = 2)
    translator.snapshot(threeEachSide)

    assertThat(translator.absoluteDeltas(book(bids = listOf(level("98", "5"))))).isNull()
    assertThat(translator.absoluteDeltas(book(asks = listOf(level("104", "1"))))).isNull()
    assertThat(translator.relative(asks = listOf(by("103", "-1")))).isNull()
  }

  @Test
  fun `when a level within the depth goes, the one that takes the last place is told`() {
    val translator = translator(depth = 2)
    translator.snapshot(threeEachSide)
    // This level was beyond the depth when it changed, so the change was not sent at the time.
    translator.absoluteDeltas(book(bids = listOf(level("98", "5"))))

    val message = translator.absoluteDeltas(book(bids = listOf(level("100", "0"))))

    assertThat(message).isEqualTo(update(bids = listOf(level("100", "0"), level("98", "5"))))
  }

  @Test
  fun `when a level arrives within the depth, the one it pushes out is told as removed`() {
    val translator = translator(depth = 2)
    translator.snapshot(threeEachSide)

    val message = translator.absoluteDeltas(book(asks = listOf(level("101.5", "4"))))
    val back = translator.absoluteDeltas(book(asks = listOf(level("101.5", "0"))))

    assertThat(message).isEqualTo(update(asks = listOf(level("101.5", "4"), level("102", "0"))))
    assertThat(back).isEqualTo(update(asks = listOf(level("101.5", "0"), level("102", "1"))))
  }

  @Test
  fun `a book kept from the messages of a depth is always the best levels to that depth`() {
    val translator = translator(depth = 2)
    val kept = sortedMapOf<BigDecimal, BigDecimal>(Comparator.reverseOrder())
    fun keep(message: VenueStreamMessage<OrderBookL2>?) {
      if (message is VenueStreamMessage.Reset) kept.clear()
      message?.value?.bids?.forEach {
        if (it.size.signum() == 0) kept.remove(it.price) else kept[it.price] = it.size
      }
    }

    keep(translator.snapshot(threeEachSide))
    keep(translator.relative(bids = listOf(by("99.5", "2"))))
    keep(translator.relative(bids = listOf(by("100", "-1"))))
    keep(translator.relative(bids = listOf(by("99.5", "-2"), by("97", "1"))))
    keep(translator.relative(bids = listOf(by("99", "-1"), by("98", "-1"))))

    assertThat(kept.map { level(it.key.toPlainString(), it.value.toPlainString()) })
        .isEqualTo(listOf(level("97", "1")))
  }

  @Test
  fun `whole books with a depth are compared to that depth`() {
    val translator = translator(depth = 2)
    val first = translator.wholeBook(threeEachSide)

    val deeper =
        translator.wholeBook(threeEachSide.copy(asks = threeEachSide.asks + level("104", "1")))
    val message =
        translator.wholeBook(threeEachSide.copy(bids = listOf(level("99", "1"), level("98", "1"))))

    assertThat(first).isNotNull()
    assertThat(first?.value?.bids).isEqualTo(listOf(level("100", "1"), level("99", "1")))
    assertThat(deeper).isNull()
    assertThat(message).isEqualTo(update(bids = listOf(level("100", "0"), level("98", "1"))))
  }

  @Test
  fun `a depth is at least one level`() {
    val refused = runCatching { translator(depth = 0) }.exceptionOrNull()

    assertThat(refused is IllegalArgumentException).isEqualTo(true)
  }
}
