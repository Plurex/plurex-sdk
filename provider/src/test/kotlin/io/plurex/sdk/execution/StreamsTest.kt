package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import java.math.BigDecimal
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class StreamsTest {
  private val instrument = Instrument.Spot("BTC", "USDT")
  private val live = limit(OrderState.LIVE, traded = "0")
  private val pending = limit(OrderState.PENDING, traded = "0")

  private fun bd(value: String) = BigDecimal(value)

  private fun limit(
      state: OrderState,
      traded: String,
      id: String = "1",
      price: String = "100",
      size: String = "1",
  ) =
      Order(
          id = id,
          createdAt = Instant.fromEpochMilliseconds(1),
          side = OrderSide.BUY,
          instrument = instrument,
          state = state,
          sizeTraded = bd(traded),
          type = Order.Limit(bd(size), bd(price)),
      )

  private fun changes(previous: Order?, next: Order) = orderChanges(previous, MergedOrder(next))

  // The changes between two copies of one order.

  @Test
  fun `an order seen for the first time opens`() {
    assertThat(changes(null, live)).containsExactly(OrderChange.Opened)
  }

  @Test
  fun `a pending order opens once it is seen working or finished`() {
    assertThat(changes(null, pending)).isEmpty()
    assertThat(changes(pending, live)).containsExactly(OrderChange.Opened)
    assertThat(changes(pending, limit(OrderState.FILLED, traded = "1")))
        .containsExactly(OrderChange.Opened, OrderChange.Filled)
    assertThat(changes(pending, limit(OrderState.REJECTED, traded = "0")))
        .containsExactly(OrderChange.Rejected(null, null))
  }

  @Test
  fun `an order first seen rejected never opens`() {
    val merged =
        MergedOrder(
            limit(OrderState.REJECTED, traded = "0"),
            rejection = OrderChange.Rejected("too small", "9"))

    assertThat(orderChanges(null, merged)).containsExactly(OrderChange.Rejected("too small", "9"))
  }

  @Test
  fun `an order first seen already finished opens, then reports how it finished`() {
    assertThat(changes(null, limit(OrderState.FILLED, traded = "1")))
        .containsExactly(OrderChange.Opened, OrderChange.Filled)
    assertThat(changes(null, limit(OrderState.CANCELLED, traded = "0.4")))
        .containsExactly(OrderChange.Opened, OrderChange.Filled, OrderChange.Cancelled)
    assertThat(changes(null, limit(OrderState.CANCELLED, traded = "0")))
        .containsExactly(OrderChange.Opened, OrderChange.Cancelled)
  }

  @Test
  fun `more size traded is a fill, partial or full`() {
    val partial = limit(OrderState.LIVE, traded = "0.4")
    val full = limit(OrderState.FILLED, traded = "1")

    assertThat(changes(live, partial)).containsExactly(OrderChange.Filled)
    assertThat(changes(partial, full)).containsExactly(OrderChange.Filled)
    // The order became filled, but its traded size did not grow. This still counts as the fill that
    // finished it.
    assertThat(changes(full.copy(state = OrderState.LIVE), full))
        .containsExactly(OrderChange.Filled)
  }

  @Test
  fun `a push that fills and cancels reports both, in that order`() {
    assertThat(changes(live, limit(OrderState.CANCELLED, traded = "0.4")))
        .containsExactly(OrderChange.Filled, OrderChange.Cancelled)
  }

  @Test
  fun `a working order that is cancelled or rejected reports only that`() {
    val rejected =
        MergedOrder(limit(OrderState.REJECTED, traded = "0"), OrderChange.Rejected("no", "7"))

    assertThat(changes(live, limit(OrderState.CANCELLED, traded = "0")))
        .containsExactly(OrderChange.Cancelled)
    assertThat(orderChanges(live, rejected)).containsExactly(OrderChange.Rejected("no", "7"))
  }

  @Test
  fun `a difference no change names is other, with the host's own status`() {
    val amended = MergedOrder(limit(OrderState.LIVE, "0", price = "101"), nativeType = "Amended")

    assertThat(orderChanges(live, amended)).containsExactly(OrderChange.Other("Amended"))
  }

  @Test
  fun `an unchanged order sends nothing, whatever the scale of its decimals`() {
    val rescaled = limit(OrderState.LIVE, traded = "0.0", price = "100.00", size = "1.000")
    val trigger = Trigger(bd("90"), TriggerCondition.REF_PRICE_LTE)
    val types =
        listOf<Pair<Order.Type, Order.Type>>(
            Order.TriggerLimit(bd("1"), bd("100"), trigger) to
                Order.TriggerLimit(bd("1.0"), bd("100.0"), trigger.copy(price = bd("90.00"))),
            Order.Market(MarketSizing.Size(bd("1"))) to Order.Market(MarketSizing.Size(bd("1.00"))),
            Order.TriggerMarket(MarketSizing.Notional(bd("50")), trigger) to
                Order.TriggerMarket(
                    MarketSizing.Notional(bd("50.0")), trigger.copy(price = bd("90.0"))),
        )
    val settled =
        live.copy(
            averagePrice = bd("100"),
            realizedPnl = AssetValue("USDT", bd("1")),
            totalFees = listOf(AssetValue("USDT", bd("0.1"))))
    val settledRescaled =
        rescaled.copy(
            averagePrice = bd("100.0"),
            realizedPnl = AssetValue("USDT", bd("1.00")),
            totalFees = listOf(AssetValue("USDT", bd("0.10"))))

    assertThat(changes(live, rescaled)).isEmpty()
    assertThat(changes(settled, settledRescaled)).isEmpty()
    for ((one, other) in types) {
      assertThat(changes(live.copy(type = one), live.copy(type = other))).isEmpty()
    }
  }

  @Test
  fun `a later time of an order's last change, and nothing else, sends nothing`() {
    val at = live.copy(updatedAt = Instant.fromEpochMilliseconds(2))
    val later = live.copy(updatedAt = Instant.fromEpochMilliseconds(3))

    assertThat(changes(live, at)).isEmpty()
    assertThat(changes(at, later)).isEmpty()
    // When something else changed too, the order that is sent has the later time.
    assertThat(changes(at, later.copy(state = OrderState.CANCELLED)))
        .containsExactly(OrderChange.Cancelled)
  }

  @Test
  fun `a closed order changes no more`() {
    val cancelled = limit(OrderState.CANCELLED, traded = "0")

    assertThat(changes(cancelled, limit(OrderState.FILLED, traded = "1"))).isEmpty()
  }

  // The order stream.

  private val live1 = NativeFeedSignal.Live

  private fun push(vararg orders: Order): NativeFeedSignal<List<Order>> =
      NativeFeedSignal.Message(orders.toList())

  /** A merger for a feed that pushes whole orders. */
  private val whole = OrderMerger<List<Order>> { message, _ -> message.map { MergedOrder(it) } }

  /** What a stream sent before it ended, and the code it ended with. */
  private fun <T> collected(stream: Flow<T>): Pair<List<T>, String?> {
    val sent = mutableListOf<T>()
    val ended = runCatching { runBlocking { stream.collect { sent += it } } }.exceptionOrNull()
    return sent to (ended as? ExecutionHostException)?.error?.code
  }

  private fun orders(
      vararg signals: NativeFeedSignal<List<Order>>,
      open: List<Order> = emptyList(),
      merger: OrderMerger<List<Order>> = whole,
  ): List<OrderStreamMessage> =
      collected(orderStream(flow { signals.forEach { emit(it) } }, { open }, merger)).first

  private fun update(change: OrderChange, order: Order) = OrderStreamMessage.Update(change, order)

  @Test
  fun `the stream is a reset with the open orders, then an update for each change`() {
    val other = limit(OrderState.LIVE, traded = "0", id = "2")
    val partial = live.copy(sizeTraded = bd("0.4"))
    val filled = limit(OrderState.FILLED, traded = "1")

    val sent = orders(live1, push(partial), push(other), push(filled), open = listOf(live))

    assertThat(sent)
        .containsExactly(
            OrderStreamMessage.Reset(listOf(live)),
            update(OrderChange.Filled, partial),
            update(OrderChange.Opened, other),
            update(OrderChange.Filled, filled))
  }

  @Test
  fun `the open orders are read only once the feed is live, and a second live sends no reset`() {
    var live = false
    var reads = 0
    val native =
        flow<NativeFeedSignal<List<Order>>> {
          live = true
          emit(NativeFeedSignal.Live)
          emit(NativeFeedSignal.Live)
        }
    val stream =
        orderStream(
            native,
            {
              reads++
              check(live) { "The open orders were read before the feed was live" }
              emptyList()
            },
            whole)

    val (sent, code) = collected(stream)

    assertThat(sent).containsExactly(OrderStreamMessage.Reset(emptyList()))
    assertThat(reads).isEqualTo(1)
    assertThat(code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a push that arrives before the reset is merged after it`() {
    val partial = live.copy(sizeTraded = bd("0.4"))

    val sent = orders(push(partial), live1, open = listOf(live))

    assertThat(sent)
        .containsExactly(
            OrderStreamMessage.Reset(listOf(live)), update(OrderChange.Filled, partial))
  }

  @Test
  fun `the reset holds only what is open, and an order in it never opens`() {
    val closed = limit(OrderState.FILLED, traded = "1", id = "2")
    val amended = limit(OrderState.LIVE, traded = "0", price = "101")

    val sent = orders(live1, push(live), push(amended), open = listOf(live, closed))

    assertThat(sent)
        .containsExactly(
            OrderStreamMessage.Reset(listOf(live)), update(OrderChange.Other(null), amended))
  }

  @Test
  fun `an order opens once, when it is first seen past pending`() {
    val partial = live.copy(sizeTraded = bd("0.4"))

    val sent = orders(live1, push(pending), push(live), push(live), push(partial))

    assertThat(sent.drop(1))
        .containsExactly(update(OrderChange.Opened, live), update(OrderChange.Filled, partial))
  }

  @Test
  fun `a pending order of the reset opens when it is seen working`() {
    val sent = orders(live1, push(live), open = listOf(pending))

    assertThat(sent)
        .containsExactly(
            OrderStreamMessage.Reset(listOf(pending)), update(OrderChange.Opened, live))
  }

  @Test
  fun `a push that fills and cancels sends filled and then cancelled, with the same order`() {
    val done = limit(OrderState.CANCELLED, traded = "0.4")

    val sent = orders(live1, push(done), open = listOf(live))

    assertThat(sent.drop(1))
        .containsExactly(update(OrderChange.Filled, done), update(OrderChange.Cancelled, done))
  }

  @Test
  fun `a late push for an order that has closed changes nothing`() {
    val cancelled = limit(OrderState.CANCELLED, traded = "0")

    val sent =
        orders(
            live1,
            push(cancelled),
            push(live),
            push(limit(OrderState.FILLED, traded = "1")),
            open = listOf(live))

    assertThat(sent.drop(1)).containsExactly(update(OrderChange.Cancelled, cancelled))
  }

  @Test
  fun `several orders of one push are each compared with the one before`() {
    val first = live.copy(sizeTraded = bd("0.4"))
    val second = limit(OrderState.FILLED, traded = "1")

    val sent = orders(live1, push(first, second, second), open = listOf(live))

    assertThat(sent.drop(1))
        .containsExactly(update(OrderChange.Filled, first), update(OrderChange.Filled, second))
  }

  @Test
  fun `the merger is given the stream's copy of an open order, and none of one it has not seen or has seen close`() {
    val seen = mutableListOf<Order?>()
    val merger =
        OrderMerger<List<Order>> { message, cached ->
          message.map {
            seen += cached(it.id)
            MergedOrder(it)
          }
        }
    val cancelled = limit(OrderState.CANCELLED, traded = "0")

    orders(live1, push(live), push(cancelled), push(cancelled), merger = merger)

    assertThat(seen).containsExactly(null, live, null)
  }

  @Test
  fun `a rejection carries the host's own words and code`() {
    val rejected = limit(OrderState.REJECTED, traded = "0")
    val merger =
        OrderMerger<List<Order>> { message, _ ->
          message.map { MergedOrder(it, OrderChange.Rejected("too small", "9")) }
        }

    val sent = orders(live1, push(rejected), merger = merger)

    assertThat(sent.drop(1))
        .containsExactly(update(OrderChange.Rejected("too small", "9"), rejected))
  }

  @Test
  fun `a stream whose feed ends ends as unavailable, live or not`() {
    val never =
        collected(orderStream(flow<NativeFeedSignal<List<Order>>> {}, { listOf(live) }, whole))
    val afterLive = collected(orderStream(flow { emit(live1) }, { listOf(live) }, whole))

    assertThat(never.first).isEmpty()
    assertThat(never.second).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(afterLive.first).containsExactly(OrderStreamMessage.Reset(listOf(live)))
    assertThat(afterLive.second).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a stream fails with what its feed, its read of the open orders or its merger fails with`() {
    fun failure(code: String) = ExecutionHostException(ExecutionError(code, "Failed"))
    val feed =
        flow<NativeFeedSignal<List<Order>>> {
          emit(NativeFeedSignal.Live)
          throw failure(ErrorCodes.CREDENTIAL_REJECTED)
        }
    val liveThenPush = flow {
      emit(live1)
      emit(push(live))
    }

    assertThat(collected(orderStream(feed, { emptyList() }, whole)).second)
        .isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(
            collected(orderStream(liveThenPush, { throw failure(ErrorCodes.RATE_LIMITED) }, whole)))
        .isEqualTo(emptyList<OrderStreamMessage>() to ErrorCodes.RATE_LIMITED)
    assertThat(
            collected(
                    orderStream(liveThenPush, { emptyList() }) { _, _ ->
                      throw failure(ErrorCodes.UPSTREAM_FAILURE)
                    })
                .second)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  // The transaction stream.

  private fun transaction(id: String) =
      Transaction(
          id = id,
          effectiveAt = Instant.fromEpochMilliseconds(1),
          amount = AssetValue("USDT", bd("1")),
          type = TransactionType.DEPOSIT,
          walletId = null,
      )

  @Test
  fun `the transaction stream is opened once the feed is live, then each posting`() {
    val native = flow {
      emit(NativeFeedSignal.Message(listOf("early")))
      emit(NativeFeedSignal.Live)
      emit(NativeFeedSignal.Live)
      emit(NativeFeedSignal.Message(listOf("a", "b")))
      emit(NativeFeedSignal.Message(emptyList()))
    }

    val (sent, code) = collected(transactionStream(native) { ids -> ids.map { transaction(it) } })

    assertThat(sent)
        .containsExactly(
            TransactionStreamMessage.Opened,
            TransactionStreamMessage.Posted(transaction("early")),
            TransactionStreamMessage.Posted(transaction("a")),
            TransactionStreamMessage.Posted(transaction("b")))
    assertThat(code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a transaction stream whose feed is never live sends nothing, and fails with what its feed does`() {
    val failing =
        flow<NativeFeedSignal<String>> {
          emit(NativeFeedSignal.Message("early"))
          throw ExecutionHostException(ExecutionError(ErrorCodes.CREDENTIAL_REJECTED, "No"))
        }

    val (sent, code) = collected(transactionStream(failing) { listOf(transaction(it)) })

    assertThat(sent).isEmpty()
    assertThat(code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
  }

  @Test
  fun `every page of a listing is followed to its end`() {
    val pages =
        mapOf(
            null to Page(listOf(1, 2), "a"), "a" to Page(emptyList(), "b"), "b" to Page(listOf(3)))
    val asked = mutableListOf<String?>()

    val items = runBlocking {
      everyPage { cursor ->
        asked += cursor
        pages.getValue(cursor)
      }
    }

    assertThat(items).containsExactly(1, 2, 3)
    assertThat(asked).containsExactly(null, "a", "b")
    assertThat(asked.first()).isNull()
  }
}
