package io.plurex.sdk.execution

import java.math.BigDecimal
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The longest that a host's or a venue's stream stays open while its exchange sends nothing at all.
 * A working connection answers pings even when the markets are quiet. A stream that has received
 * nothing for this long has therefore lost its connection, and ends with [ErrorCodes.UNAVAILABLE].
 * So while a stream is open, the last thing it said about a market was still true at most this long
 * ago.
 */
val STREAM_SILENCE_LIMIT: Duration = 30.seconds

/*
 * Functions that build a host's two streams from its exchange's own feed. The order stream sends a
 * reset with the open orders, and then an update for each change. The transaction stream sends an
 * opened message, and then each posting.
 */

/**
 * What the feed that a host reads from its exchange passes to [orderStream] and to
 * [transactionStream].
 */
sealed interface NativeFeedSignal<out NATIVE> {
  /** The feed is live: everything that happens on the account from now on is pushed. */
  data object Live : NativeFeedSignal<Nothing>

  data class Message<NATIVE>(val native: NATIVE) : NativeFeedSignal<NATIVE>
}

/**
 * One order as the host has merged it after a native message. [order] is the whole order after the
 * message. The other two fields hold what [order] cannot. [rejection] says why the host rejected
 * the order. [nativeType] is the host's own status, for a change that nothing else describes.
 */
data class MergedOrder(
    val order: Order,
    val rejection: OrderChange.Rejected? = null,
    val nativeType: String? = null,
)

/**
 * Merges one native message into the orders it changes. [cached] is the stream's copy of an open
 * order, or null when the stream has not seen the order or has seen it close. The entries returned
 * are applied in order, so several entries for one order, such as two fills, are each compared with
 * the entry before.
 */
fun interface OrderMerger<NATIVE> {
  suspend fun merge(message: NATIVE, cached: (orderId: String) -> Order?): List<MergedOrder>
}

/**
 * The order stream of a host that follows its exchange's own feed. It waits until [native] is live,
 * reads the open orders with [openOrders] and sends them first, as the reset. Then it merges each
 * native message with [merger] and sends an update for each change that [orderChanges] finds. A
 * native message that arrives before the reset is merged after the reset is sent.
 *
 * The stream fails with whatever [native], [openOrders] or [merger] fails with. The stream never
 * ends without an error, so when [native] ends without one, the stream fails with
 * [ErrorCodes.UNAVAILABLE].
 */
fun <NATIVE> orderStream(
    native: Flow<NativeFeedSignal<NATIVE>>,
    openOrders: suspend () -> List<Order>,
    merger: OrderMerger<NATIVE>,
): Flow<OrderStreamMessage> = flow {
  var snapshots: OrderSnapshots? = null
  val early = mutableListOf<NATIVE>()

  suspend fun FlowCollector<OrderStreamMessage>.merge(into: OrderSnapshots, message: NATIVE) {
    for (merged in merger.merge(message, into::get)) {
      for (change in into.apply(merged)) emit(OrderStreamMessage.Update(change, merged.order))
    }
  }

  native.readAhead { signal ->
    val held = snapshots
    when (signal) {
      NativeFeedSignal.Live ->
          if (held == null) {
            val seeded = OrderSnapshots(openOrders())
            snapshots = seeded
            emit(OrderStreamMessage.Reset(seeded.open()))
            early.forEach { merge(seeded, it) }
            early.clear()
          }
      is NativeFeedSignal.Message ->
          if (held == null) early += signal.native else merge(held, signal.native)
    }
  }
  throw feedEnded()
}

/**
 * The transaction stream of a host that follows its exchange's own feed. It sends the opened
 * message once [native] is live, and then each posting that [transactions] reads from a native
 * message. A native message that arrives before the feed is live is sent after the opened message.
 *
 * The stream fails with whatever [native] or [transactions] fails with. The stream never ends
 * without an error, so when [native] ends without one, the stream fails with
 * [ErrorCodes.UNAVAILABLE].
 */
fun <NATIVE> transactionStream(
    native: Flow<NativeFeedSignal<NATIVE>>,
    transactions: suspend (NATIVE) -> List<Transaction>,
): Flow<TransactionStreamMessage> = flow {
  var opened = false
  val early = mutableListOf<NATIVE>()

  suspend fun FlowCollector<TransactionStreamMessage>.post(message: NATIVE) {
    for (transaction in transactions(message)) emit(TransactionStreamMessage.Posted(transaction))
  }

  native.readAhead { signal ->
    when (signal) {
      NativeFeedSignal.Live ->
          if (!opened) {
            opened = true
            emit(TransactionStreamMessage.Opened)
            early.forEach { post(it) }
            early.clear()
          }
      is NativeFeedSignal.Message -> if (opened) post(signal.native) else early += signal.native
    }
  }
  throw feedEnded()
}

/**
 * Passes each item of this flow to [handle], one at a time, and keeps reading the flow while
 * [handle] works. The feed is therefore still read, and its messages are kept, while the open
 * orders are being read. If the flow fails, the items read before the failure are handled first,
 * and then the failure is thrown.
 */
private suspend fun <T> Flow<T>.readAhead(handle: suspend (T) -> Unit) = coroutineScope {
  val read = Channel<T>(NATIVE_BUFFER)
  val reader = launch {
    try {
      collect { read.send(it) }
      read.close()
    } catch (e: CancellationException) {
      // If the feed was cancelled but this stream was not, the feed has stopped, and that is an
      // error. If the feed was cancelled because this stream was, it is not.
      read.close(if (isActive) feedEnded(e) else e)
      throw e
    } catch (e: Throwable) {
      read.close(e)
    }
  }
  try {
    for (item in read) handle(item)
  } finally {
    reader.cancel()
  }
}

/**
 * Reads a paged listing to the end and returns every item, for example the open orders for a reset.
 */
suspend fun <T> everyPage(page: suspend (cursor: String?) -> Page<T>): List<T> = buildList {
  var cursor: String? = null
  do {
    val next = page(cursor)
    addAll(next.items)
    cursor = next.nextCursor
  } while (cursor != null)
}

/**
 * The changes from [previous], the stream's copy of an order, to the order after a native message,
 * in the order they are sent.
 *
 * An order opens at most once, when it is first seen in a state other than [OrderState.PENDING]. An
 * order that is first seen rejected is only rejected. One that is first seen already traded is
 * opened and then filled. One that is first seen cancelled is opened, then filled if it traded, and
 * then cancelled. A push that both fills and cancels an order gives a fill and then a cancel.
 *
 * A closed order has no further changes. A difference that no other change describes is
 * [OrderChange.Other]. When only the time of the last change differs, no change is sent. The stream
 * keeps the new time, and the order's next update carries it.
 */
fun orderChanges(previous: Order?, merged: MergedOrder): List<OrderChange> {
  val next = merged.order
  val rejected = { merged.rejection ?: OrderChange.Rejected() }
  if (previous == null || previous.state == OrderState.PENDING) {
    return when (next.state) {
      OrderState.PENDING -> emptyList()
      OrderState.REJECTED -> listOf(rejected())
      else ->
          buildList {
            add(OrderChange.Opened)
            if (next.sizeTraded.signum() > 0 || next.state == OrderState.FILLED)
                add(OrderChange.Filled)
            if (next.state == OrderState.CANCELLED) add(OrderChange.Cancelled)
          }
    }
  }
  if (previous.state.isClosed()) return emptyList()
  val changes = buildList {
    val traded = next.sizeTraded > previous.sizeTraded
    if (traded) add(OrderChange.Filled)
    if (next.state != previous.state) {
      when (next.state) {
        OrderState.FILLED -> if (!traded) add(OrderChange.Filled)
        OrderState.CANCELLED -> add(OrderChange.Cancelled)
        OrderState.REJECTED -> add(rejected())
        OrderState.PENDING,
        OrderState.LIVE -> Unit
      }
    }
  }
  if (changes.isNotEmpty()) return changes
  return if (next.canonical() == previous.canonical()) emptyList()
  else listOf(OrderChange.Other(merged.nativeType))
}

/**
 * The stream's own copy of the account's orders. It holds the open orders by ID, and the IDs of the
 * orders that closed while the stream was open, so that a late push for a closed order changes
 * nothing.
 */
private class OrderSnapshots(seed: List<Order>) {
  private val open = LinkedHashMap<String, Order>()
  private val closed = LinkedHashSet<String>()

  init {
    seed.filterNot { it.state.isClosed() }.forEach { open[it.id] = it }
  }

  fun open(): List<Order> = open.values.toList()

  fun get(orderId: String): Order? = open[orderId]

  fun apply(merged: MergedOrder): List<OrderChange> {
    val order = merged.order
    if (order.id in closed) return emptyList()
    val changes = orderChanges(open[order.id], merged)
    if (order.state.isClosed()) {
      open.remove(order.id)
      closed.add(order.id)
      if (closed.size > MAX_REMEMBERED_CLOSED) closed.remove(closed.first())
    } else {
      open[order.id] = order
    }
    return changes
  }
}

private const val MAX_REMEMBERED_CLOSED = 10_000

/**
 * How many native messages are read ahead while the stream is busy with one. After that, reading
 * the feed waits.
 */
private const val NATIVE_BUFFER = 128

private fun feedEnded(cause: Throwable? = null) =
    ExecutionHostException(ExecutionError(ErrorCodes.UNAVAILABLE, "The host's stream ended"), cause)

/**
 * A copy for comparing orders. It ignores the scale of decimals and the time of the last change.
 */
private fun Order.canonical(): Order =
    copy(
        updatedAt = null,
        sizeTraded = sizeTraded.canonical(),
        averagePrice = averagePrice?.canonical(),
        realizedPnl = realizedPnl?.canonical(),
        totalFees = totalFees.map { it.canonical() },
        type =
            when (type) {
              is Order.Limit ->
                  type.copy(size = type.size.canonical(), price = type.price.canonical())
              is Order.TriggerLimit ->
                  type.copy(
                      size = type.size.canonical(),
                      price = type.price.canonical(),
                      trigger = type.trigger.canonical())
              is Order.Market -> type.copy(sizing = type.sizing?.canonical())
              is Order.TriggerMarket ->
                  type.copy(sizing = type.sizing?.canonical(), trigger = type.trigger.canonical())
            })

private fun Trigger.canonical(): Trigger = copy(price = price.canonical())

private fun MarketSizing.canonical(): MarketSizing =
    when (this) {
      is MarketSizing.Size -> copy(size = size.canonical())
      is MarketSizing.Notional -> copy(notional = notional.canonical())
    }

private fun AssetValue.canonical(): AssetValue = copy(value = value.canonical())

private fun BigDecimal.canonical(): BigDecimal = stripTrailingZeros()
