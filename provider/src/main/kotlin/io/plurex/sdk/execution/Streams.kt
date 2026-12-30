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
 * The longest that a stream of a host or a venue stays open while its exchange says nothing at all.
 * An exchange that is there answers pings, however quiet its markets are, so a stream that has
 * heard nothing for this long has lost its connection, and ends with [ErrorCodes.UNAVAILABLE].
 * While a stream is open, then, what it last said of a market was still true at most this long ago.
 */
val STREAM_SILENCE_LIMIT: Duration = 30.seconds

/*
 * What a host that follows an exchange's own feed builds its two streams with: the order stream,
 * which is a reset with the open orders and then an update for each change, and the transaction
 * stream, which is opened and then each posting.
 */

/**
 * What a host's own feed from its exchange delivers to [orderStream] and to [transactionStream].
 */
sealed interface NativeFeedSignal<out NATIVE> {
  /** The feed is live: anything the account does from now on is pushed. */
  data object Live : NativeFeedSignal<Nothing>

  data class Message<NATIVE>(val native: NATIVE) : NativeFeedSignal<NATIVE>
}

/**
 * One order as the host has merged it after a native message. [order] is the whole order after the
 * message. [rejection] and [nativeType] hold what [order] cannot: why the host rejected the order,
 * and the host's own status for a change that nothing else describes.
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
 * Hands each item of this flow to [handle] in turn, and reads the flow on beside it, so that a feed
 * goes on being read while the open orders are, and what it pushes meanwhile is kept. What was read
 * before the flow failed is handled before the failure is thrown.
 */
private suspend fun <T> Flow<T>.readAhead(handle: suspend (T) -> Unit) = coroutineScope {
  val read = Channel<T>(NATIVE_BUFFER)
  val reader = launch {
    try {
      collect { read.send(it) }
      read.close()
    } catch (e: CancellationException) {
      // A feed that was cancelled from within, while whoever reads this stream is still there, has
      // stopped; one that was cancelled with this stream is not a failure of the feed.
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
 * Every item of a paged listing, following its cursor to the end, such as the open orders for a
 * reset.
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
 * The changes between the stream's copy of an order, [previous], and the order after a native
 * message, in the order they are sent. An order opens at most once, when it is first seen past
 * [OrderState.PENDING]. An order first seen rejected is only rejected; one first seen already
 * traded is opened and then filled; and one first seen cancelled is cancelled last. A push that
 * both fills and cancels an order gives a fill and then a cancel. A closed order has no further
 * changes, and a difference that no other change describes is [OrderChange.Other]. When only the
 * time of the last change differs, there is no change to send: the stream keeps the new time, and
 * the order's next update carries it.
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
 * The stream's own copy of the account's orders: the open ones by ID, and the IDs of those that
 * closed while it followed them, so that a late push for a closed order changes nothing.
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
 * The native messages read ahead while the stream is busy with one, before the feed is held back.
 */
private const val NATIVE_BUFFER = 128

private fun feedEnded(cause: Throwable? = null) =
    ExecutionHostException(ExecutionError(ErrorCodes.UNAVAILABLE, "The host's stream ended"), cause)

/**
 * Equal orders are equal whatever the scale of their decimals, and whenever the host says it last
 * changed them.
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
