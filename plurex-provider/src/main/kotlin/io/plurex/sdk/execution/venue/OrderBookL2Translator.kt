package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import java.math.BigDecimal
import java.util.TreeMap
import kotlin.time.Instant

/**
 * A change to the total size at one price of a book: [change] is added to the size resting there.
 */
data class OrderBookSizeChange(val price: BigDecimal, val change: BigDecimal)

/**
 * The error a venue's stream ends with when it no longer knows the state of [instrument], for
 * example when a book change arrives that cannot apply to the book it holds. It carries
 * [ErrorCodes.UNAVAILABLE]: whoever collects the stream opens a new one, and gets the whole state
 * again.
 */
fun lostPlace(instrument: Instrument, why: String): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(
            ErrorCodes.UNAVAILABLE, "The stream lost track of ${instrument.name()}: $why"))

/**
 * Turns the book messages an exchange sends for one market into the single form every venue stream
 * uses: a [VenueStreamMessage.Reset] with the whole book, bids from the highest price down and asks
 * from the lowest up, then a [VenueStreamMessage.Update] for each change, with only the levels that
 * changed, each with its new total size, where zero removes the level.
 *
 * One translator serves one market of one stream and holds that market's book until the stream
 * ends. It is called from the stream's own coroutine and is not safe to share. Your provider plugin
 * parses each native message and calls the function that fits it:
 * - [snapshot] for a whole book that the exchange sends as the base for the changes that follow;
 * - [absoluteDeltas] for levels that changed, each with its new total size;
 * - [relativeDeltas] for levels that changed, each with what its size changed by;
 * - [wholeBook] for an exchange that sends the whole book every time.
 *
 * The levels given can be in any order, and a level with no size counts as not there. A call whose
 * change leaves the book as last sent returns null, and there is nothing to send.
 *
 * With a [depth], the book sent is the best [depth] levels of each side, and a level beyond them is
 * never sent. Every level given is still held, so the sent book stays full as it moves: when a
 * level within the depth is removed, the level that moves into the last place is sent as changed,
 * and when a new level enters the depth, the level it pushes out is sent as removed. Without a
 * depth, the book sent is every level held.
 *
 * A change that leaves a bid at or above an ask means the removal of a level was missed. The book
 * is repaired rather than ended: the level in the change is the newer information, so the levels on
 * the other side that it meets or crosses are removed, and are sent as removed in the same update.
 * When a bid and an ask in the same change meet each other, neither is newer, and both are removed.
 * A book passed to [wholeBook] is the exchange's own each time and is not repaired.
 *
 * [absoluteDeltas] and [relativeDeltas] throw [lostPlace] when the exchange sends a change before
 * any book, since there is nothing for it to change. Your plugin throws it too when it sees a gap
 * in the exchange's own sequence numbers.
 */
class OrderBookL2Translator(private val instrument: Instrument, private val depth: Int? = null) {
  init {
    require(depth == null || depth > 0) { "An order book's depth must be at least one level" }
  }

  private val bids = Side(Comparator.reverseOrder())
  private val asks = Side(Comparator.naturalOrder())

  /** Whether a book has been told, which any change is a change to. */
  private var told = false

  /** A whole book from the exchange. It replaces the book held, and is sent whole. */
  fun snapshot(book: OrderBookL2): VenueStreamMessage.Reset<OrderBookL2> {
    bids.replace(book.bids)
    asks.replace(book.asks)
    told = true
    return VenueStreamMessage.Reset(
        instrument, OrderBookL2(bids.told(), asks.told(), book.observedAt, book.receivedAt))
  }

  /**
   * Levels that changed, each with its new total size, where zero removes the level. Null when
   * nothing in the sent book changed.
   */
  fun absoluteDeltas(levels: OrderBookL2): VenueStreamMessage.Update<OrderBookL2>? {
    requireTold()
    val bidsWatched = bids.watch(levels.bids.map { it.price })
    val asksWatched = asks.watch(levels.asks.map { it.price })
    bids.set(levels.bids)
    asks.set(levels.asks)
    heal(
        bidsWatched,
        asksWatched,
        levels.bids.filter { it.size.signum() > 0 }.map { it.price },
        levels.asks.filter { it.size.signum() > 0 }.map { it.price },
    )
    return update(bidsWatched, asksWatched, levels.observedAt, levels.receivedAt)
  }

  /**
   * Levels that changed, each with the amount its total size changed by. A level whose size falls
   * to zero or below is removed. Null when nothing in the sent book changed.
   */
  fun relativeDeltas(
      bids: List<OrderBookSizeChange>,
      asks: List<OrderBookSizeChange>,
      observedAt: Instant?,
      receivedAt: Instant,
  ): VenueStreamMessage.Update<OrderBookL2>? {
    requireTold()
    val bidsWatched = this.bids.watch(bids.map { it.price })
    val asksWatched = this.asks.watch(asks.map { it.price })
    this.bids.add(bids)
    this.asks.add(asks)
    heal(
        bidsWatched,
        asksWatched,
        bids.filter { it.change.signum() > 0 }.map { it.price },
        asks.filter { it.change.signum() > 0 }.map { it.price },
    )
    return update(bidsWatched, asksWatched, observedAt, receivedAt)
  }

  /**
   * The whole book, from an exchange that sends it every time. The first is sent whole. Each later
   * one is sent as the levels that differ from the one before, or null when none differ.
   */
  fun wholeBook(book: OrderBookL2): VenueStreamMessage<OrderBookL2>? {
    if (!told) return snapshot(book)
    val bidsWatched = bids.watch(null)
    val asksWatched = asks.watch(null)
    bids.replace(book.bids)
    asks.replace(book.asks)
    return update(bidsWatched, asksWatched, book.observedAt, book.receivedAt)
  }

  private fun requireTold() {
    if (!told)
        throw lostPlace(instrument, "an order book update arrived before the full order book")
  }

  /**
   * Uncrosses the book after a change that gave [givenBids] and [givenAsks] a size. A level the
   * change gave is newer than one it did not, so first the older levels of each side that a given
   * level of the other meets or passes are removed. If the book is still crossed, levels the one
   * change gave meet each other, and those are removed from both sides.
   */
  private fun heal(
      bidsWatched: Side.Watch,
      asksWatched: Side.Watch,
      givenBids: List<BigDecimal>,
      givenAsks: List<BigDecimal>,
  ) {
    val newBids = givenBids.filter { bids.holds(it) }
    val newAsks = givenAsks.filter { asks.holds(it) }
    newBids.maxOrNull()?.let { highest ->
      asksWatched.remove(
          asks.through(highest).filter { ask -> newAsks.none { it.compareTo(ask) == 0 } })
    }
    newAsks.minOrNull()?.let { lowest ->
      bidsWatched.remove(
          bids.through(lowest).filter { bid -> newBids.none { it.compareTo(bid) == 0 } })
    }
    val bid = bids.best() ?: return
    val ask = asks.best() ?: return
    if (bid < ask) return
    bidsWatched.remove(newBids.filter { it >= ask })
    asksWatched.remove(newAsks.filter { it <= bid })
  }

  private fun update(
      bidsWatched: Side.Watch,
      asksWatched: Side.Watch,
      observedAt: Instant?,
      receivedAt: Instant,
  ): VenueStreamMessage.Update<OrderBookL2>? {
    val changedBids = bidsWatched.changes()
    val changedAsks = asksWatched.changes()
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

    fun holds(price: BigDecimal): Boolean = price in levels

    /** The prices held from the best to [price], [price] included. */
    fun through(price: BigDecimal): List<BigDecimal> = levels.headMap(price, true).keys.toList()

    /**
     * A watch on this side as it is now, to say later what changed of the told levels. [prices] are
     * the only prices a change is to touch where that is known, which spares reading a whole side
     * that has no depth.
     */
    fun watch(prices: List<BigDecimal>?): Watch = Watch(prices)

    inner class Watch(prices: List<BigDecimal>?) {
      private val toldBefore = if (depth != null || prices == null) told() else null
      private val before = TreeMap<BigDecimal, OrderBookLevel?>(order)

      init {
        if (toldBefore == null) for (price in prices.orEmpty()) note(price)
      }

      private fun note(price: BigDecimal) {
        if (price !in before) before[price] = levels[price]
      }

      /** Removes levels the change did not name, which are then among what changed. */
      fun remove(prices: List<BigDecimal>) {
        for (price in prices) {
          if (toldBefore == null) note(price)
          levels.remove(price)
        }
      }

      /** What changed of the told levels since the watch began, best price first. */
      fun changes(): List<OrderBookLevel> =
          if (toldBefore != null) differences(toldBefore, told())
          else before.entries.mapNotNull { (price, was) -> difference(was, levels[price]) }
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
