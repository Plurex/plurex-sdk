package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import java.math.BigDecimal
import java.util.TreeMap
import kotlin.time.Instant

/** A change to the total size at one price of a book: [change] is added to what rests there. */
data class OrderBookSizeChange(val price: BigDecimal, val change: BigDecimal)

/**
 * What a venue's stream ends with when it can no longer say what the state of [instrument] is, as
 * when a change to a book arrives that the book it holds cannot take. It is
 * [ErrorCodes.UNAVAILABLE]: whoever collects the stream opens another, and is given the whole state
 * again.
 */
fun lostPlace(instrument: Instrument, why: String): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(
            ErrorCodes.UNAVAILABLE, "The stream lost its place in ${instrument.name()}: $why"))

/**
 * Turns what an exchange sends of one market's book into the one form a venue's stream has: a
 * [VenueStreamMessage.Reset] carrying the whole book, bids from the highest price down and asks
 * from the lowest up, then a [VenueStreamMessage.Update] for each change, carrying only the levels
 * that changed, each with its new total size, where zero removes the level.
 *
 * One translator serves one market of one stream and holds that market's book, which is gone with
 * the stream. It is called from the stream's own coroutine and is not safe to share. The provider
 * parses each native message and calls what fits it:
 * - [snapshot] for a whole book the exchange sends as the start of what follows;
 * - [absoluteDeltas] for levels that changed, each with its new total size;
 * - [relativeDeltas] for levels that changed, each with what its size changed by;
 * - [wholeBook] for an exchange that sends the whole book every time.
 *
 * Whatever is given is taken in any order, and a level with no size is a level that is not there. A
 * call whose change leaves the book as it was told returns null, and there is nothing to send.
 *
 * With a [depth], the book that is told is the best [depth] levels of each side, and a level beyond
 * them is never mentioned. Every level given is still held, so the told book stays whole as it
 * moves: when a level within the depth goes, the one that takes the last place is told as a level
 * that changed, and when a level arrives within the depth, the one it pushes out is told as
 * removed. Without one, the book told is every level held.
 *
 * [absoluteDeltas] and [relativeDeltas] throw [lostPlace] where the exchange sent a change before
 * any book, and where a change leaves the best bid at or above the best ask: a level was missed,
 * and the book held is no longer the exchange's. Nothing is guessed to mend it. After that only a
 * [snapshot] or a [wholeBook] puts the translator right, and a provider that has neither to come
 * lets the exception end the stream.
 */
class OrderBookL2Translator(private val instrument: Instrument, private val depth: Int? = null) {
  init {
    require(depth == null || depth > 0) { "A book's depth is at least one level" }
  }

  private val bids = Side(Comparator.reverseOrder())
  private val asks = Side(Comparator.naturalOrder())

  /** Whether a book has been told, which any change is a change to. */
  private var told = false

  /** A whole book from the exchange. It replaces the book held, and is told whole. */
  fun snapshot(book: OrderBookL2): VenueStreamMessage.Reset<OrderBookL2> {
    bids.replace(book.bids)
    asks.replace(book.asks)
    told = true
    return VenueStreamMessage.Reset(
        instrument, OrderBookL2(bids.told(), asks.told(), book.observedAt, book.receivedAt))
  }

  /**
   * Levels that changed, each with its new total size, where zero removes the level. Null when
   * nothing of the told book changed.
   */
  fun absoluteDeltas(levels: OrderBookL2): VenueStreamMessage.Update<OrderBookL2>? {
    requireTold()
    val changedBids = bids.changed(levels.bids.map { it.price }) { bids.set(levels.bids) }
    val changedAsks = asks.changed(levels.asks.map { it.price }) { asks.set(levels.asks) }
    return update(changedBids, changedAsks, levels.observedAt, levels.receivedAt)
  }

  /**
   * Levels that changed, each with what its total size changed by. A level whose size comes to
   * nothing, or to less, is removed. Null when nothing of the told book changed.
   */
  fun relativeDeltas(
      bids: List<OrderBookSizeChange>,
      asks: List<OrderBookSizeChange>,
      observedAt: Instant?,
      receivedAt: Instant,
  ): VenueStreamMessage.Update<OrderBookL2>? {
    requireTold()
    val changedBids = this.bids.changed(bids.map { it.price }) { this.bids.add(bids) }
    val changedAsks = this.asks.changed(asks.map { it.price }) { this.asks.add(asks) }
    return update(changedBids, changedAsks, observedAt, receivedAt)
  }

  /**
   * The whole book, from an exchange that sends it every time. The first is told whole. Each one
   * after is told as the levels that differ from the one before, and is null when none does.
   */
  fun wholeBook(book: OrderBookL2): VenueStreamMessage<OrderBookL2>? {
    if (!told) return snapshot(book)
    val changedBids = bids.changed { bids.replace(book.bids) }
    val changedAsks = asks.changed { asks.replace(book.asks) }
    if (changedBids.isEmpty() && changedAsks.isEmpty()) return null
    return VenueStreamMessage.Update(
        instrument, OrderBookL2(changedBids, changedAsks, book.observedAt, book.receivedAt))
  }

  private fun requireTold() {
    if (!told) throw lostPlace(instrument, "a change to the book arrived before the book")
  }

  private fun update(
      changedBids: List<OrderBookLevel>,
      changedAsks: List<OrderBookLevel>,
      observedAt: Instant?,
      receivedAt: Instant,
  ): VenueStreamMessage.Update<OrderBookL2>? {
    val bid = bids.best()
    val ask = asks.best()
    if (bid != null && ask != null && bid >= ask) {
      told = false
      throw lostPlace(
          instrument,
          "a change left the best bid, ${bid.toPlainString()}, at or above the best ask, " +
              ask.toPlainString())
    }
    if (changedBids.isEmpty() && changedAsks.isEmpty()) return null
    return VenueStreamMessage.Update(
        instrument, OrderBookL2(changedBids, changedAsks, observedAt, receivedAt))
  }

  /** One side of the book, every level given, with the best price first. */
  private inner class Side(private val order: Comparator<BigDecimal>) {
    // Keyed by price as a number, so that 100.0 and 100.00 are one level.
    private val levels = TreeMap<BigDecimal, OrderBookLevel>(order)

    fun best(): BigDecimal? = if (levels.isEmpty()) null else levels.firstKey()

    /** The levels that are told: the best of them to the depth, or all of them. */
    fun told(): List<OrderBookLevel> =
        if (depth == null) levels.values.toList() else levels.values.take(depth)

    fun replace(whole: List<OrderBookLevel>) {
      levels.clear()
      set(whole)
    }

    fun set(changes: List<OrderBookLevel>) {
      for (level in changes) {
        if (level.size.signum() > 0) levels[level.price] = level else levels.remove(level.price)
      }
    }

    fun add(changes: List<OrderBookSizeChange>) {
      for (change in changes) {
        val size = (levels[change.price]?.size ?: BigDecimal.ZERO) + change.change
        if (size.signum() > 0) levels[change.price] = OrderBookLevel(change.price, size)
        else levels.remove(change.price)
      }
    }

    /**
     * What [change] changes of the told levels, best price first. [prices] are the only prices it
     * touches where that is known, which spares reading a whole side that has no depth.
     */
    fun changed(prices: List<BigDecimal>? = null, change: () -> Unit): List<OrderBookLevel> {
      if (depth != null || prices == null) {
        val before = told()
        change()
        return differences(before, told())
      }
      val before = TreeMap<BigDecimal, OrderBookLevel?>(order)
      for (price in prices) if (price !in before) before[price] = levels[price]
      change()
      return before.entries.mapNotNull { (price, was) -> difference(was, levels[price]) }
    }

    /** The levels that differ between two tellings of this side, each best price first. */
    private fun differences(
        before: List<OrderBookLevel>,
        after: List<OrderBookLevel>,
    ): List<OrderBookLevel> {
      val changes = mutableListOf<OrderBookLevel>()
      var i = 0
      var j = 0
      while (i < before.size || j < after.size) {
        val was = before.getOrNull(i)
        val now = after.getOrNull(j)
        val compared =
            when {
              was == null -> 1
              now == null -> -1
              else -> order.compare(was.price, now.price)
            }
        when {
          compared < 0 -> difference(was, null).also { i++ }
          compared > 0 -> difference(null, now).also { j++ }
          else ->
              difference(was, now).also {
                i++
                j++
              }
        }?.let { changes += it }
      }
      return changes
    }

    /** One level as an update says it, or null where it is as it was. */
    private fun difference(was: OrderBookLevel?, now: OrderBookLevel?): OrderBookLevel? =
        when {
          now == null -> was?.let { OrderBookLevel(it.price, BigDecimal.ZERO) }
          was == null || was.size.compareTo(now.size) != 0 -> now
          else -> null
        }
  }
}
