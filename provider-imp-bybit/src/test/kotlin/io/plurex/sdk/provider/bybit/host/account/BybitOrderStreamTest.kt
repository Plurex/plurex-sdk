package io.plurex.sdk.provider.bybit.host.account

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.BybitExecutionHost
import io.plurex.sdk.provider.bybit.FakeBybitV5Client
import io.plurex.sdk.provider.bybit.client.BybitOrderInternal
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitSideV5
import io.plurex.sdk.provider.bybit.client.BybitV5AccountSubMessage
import io.plurex.sdk.provider.bybit.client.BybitV5Order
import io.plurex.sdk.provider.bybit.client.BybitV5OrderStatus
import io.plurex.sdk.provider.bybit.client.BybitV5OrderType
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.host.orders.toOrder
import io.plurex.sdk.provider.bybit.warmMarkets
import io.plurex.sdk.provider.bybit.withMarkets
import java.math.BigDecimal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class BybitOrderStreamTest {
  private val account = Credential.ApiKey(BYBIT_ID, "key", "secret")
  private val btcSpot = Instrument.Spot("BTC", "USDT")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val btcUsdcPerp = Instrument.Perp("BTC", "USDC")
  private val btcPerpInv = Instrument.PerpInv("BTC", "USD")
  private val client = FakeBybitV5Client().apply { withMarkets() }

  /** The host whose order stream is tested. */
  private val testObj = BybitExecutionHost(client, warmMarkets(client))

  private fun bd(value: String) = BigDecimal(value)

  /** An order as the order topic pushes it: complete, and with its own category. */
  private fun pushed(
      orderId: String,
      status: BybitV5OrderStatus,
      traded: String = "0",
      category: BybitProductType? = BybitProductType.linear,
      symbol: String = "BTCUSDT",
      price: String = "60000",
      rejectReason: String? = "EC_NoError",
  ) =
      BybitOrderInternal(
          category = category,
          createdTime = "1700000000000",
          orderStatus = status,
          orderId = orderId,
          symbol = symbol,
          qty = bd("0.01"),
          side = BybitSideV5.Buy,
          price = bd(price),
          avgPrice = bd(price).takeIf { bd(traded).signum() > 0 },
          cumExecQty = bd(traded),
          cumFeeDetail = mapOf("USDT" to "0.3").takeIf { bd(traded).signum() > 0 },
          orderType = BybitV5OrderType.Limit,
          rejectReason = rejectReason,
          createType = "CreateByUser",
          reduceOnly = false,
          timeInForce = "GTC",
          positionIdx = 0,
      )

  private fun push(vararg orders: BybitOrderInternal): NativeFeedSignal<BybitV5AccountSubMessage> =
      NativeFeedSignal.Message(BybitV5AccountSubMessage("order", orders.toList()))

  private fun feed(vararg signals: NativeFeedSignal<BybitV5AccountSubMessage>) {
    client.accountFeed = { flow { signals.forEach { emit(it) } } }
  }

  /** The messages of a stream before it ended, and the error code it ended with. */
  private fun <T> collected(stream: Flow<T>): Pair<List<T>, String?> {
    val sent = mutableListOf<T>()
    val ended = runCatching { runBlocking { stream.collect { sent += it } } }.exceptionOrNull()
    return sent to (ended as? ExecutionHostException)?.error?.code
  }

  private fun updates(): List<OrderStreamMessage.Update> =
      collected(testObj.subscribeToOrders(account)).first.drop(1).map {
        it as OrderStreamMessage.Update
      }

  @Test
  fun `the stream opens with the account's open orders, read once Bybit's feed is live`() {
    val resting = runBlocking {
      val limit = NewOrder.Limit(bd("0.001"), bd("60000"), LimitOrderTif.GTC, postOnly = false)
      val placed =
          testObj.submitOrder(account, NewOrder(btcSpot, OrderSide.BUY, null, false, null, limit))
      testObj.getOrder(account, OrderIdentifier.ById(placed.id))
    }
    client.calls.clear()
    feed(NativeFeedSignal.Live)

    val (sent, code) = collected(testObj.subscribeToOrders(account))

    assertThat(sent).containsExactly(OrderStreamMessage.Reset(listOf(resting)))
    // The feed is opened first. The open orders of each category are read after that.
    assertThat(client.calls.first()).isEqualTo("subscribeToAccount")
    assertThat(client.calls.drop(1).toSet())
        .isEqualTo(setOf("getOrdersPage", "symbolsToInstruments"))
    // Bybit's feed ended, and the end of a stream is always an error.
    assertThat(code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `nothing is asked of Bybit until the stream is collected`() {
    testObj.subscribeToOrders(account)

    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `each push is the order after it, and each change is named`() {
    val partial = pushed("o-1", BybitV5OrderStatus.PartiallyFilled, traded = "0.004")
    val filled = pushed("o-1", BybitV5OrderStatus.Filled, traded = "0.01")
    feed(
        NativeFeedSignal.Live,
        push(pushed("o-1", BybitV5OrderStatus.Created)),
        push(pushed("o-1", BybitV5OrderStatus.New)),
        push(partial),
        push(filled),
        // A late push for a closed order changes nothing.
        push(pushed("o-1", BybitV5OrderStatus.New)))

    val updates = updates()

    assertThat(updates.map { it.change })
        .containsExactly(OrderChange.Opened, OrderChange.Filled, OrderChange.Filled)
    assertThat(updates.map { it.order.state })
        .containsExactly(OrderState.LIVE, OrderState.LIVE, OrderState.FILLED)
    assertThat(updates.map { it.order.id }.distinct()).containsExactly("BTC-USDT-PERP::o-1")
    assertThat(updates[1].order.sizeTraded).isEqualTo(bd("0.004"))
    assertThat(updates[2].order.totalFees).containsExactly(AssetValue("USDT", bd("0.3")))
    assertThat(updates[2].order.averagePrice).isEqualTo(bd("60000"))
  }

  @Test
  fun `a pushed order is the order the host reads, whatever of it Bybit pushes`() {
    val native = pushed("o-1", BybitV5OrderStatus.New)
    feed(NativeFeedSignal.Live, push(native))

    val order = updates().single().order

    assertThat(order).isEqualTo(native.toBybitV5Order().toOrder(btcPerp))
    assertThat(order.instrument).isEqualTo(btcPerp)
  }

  @Test
  fun `a push that fills and cancels is filled and then cancelled, with the same order`() {
    feed(
        NativeFeedSignal.Live,
        push(pushed("o-1", BybitV5OrderStatus.New)),
        push(pushed("o-1", BybitV5OrderStatus.Cancelled, traded = "0.004")),
        push(
            pushed(
                "o-2",
                BybitV5OrderStatus.PartiallyFilledCanceled,
                traded = "0.004",
                category = BybitProductType.spot)))

    val updates = updates()

    assertThat(updates.map { it.order.instrument to it.change })
        .containsExactly(
            btcPerp to OrderChange.Opened,
            btcPerp to OrderChange.Filled,
            btcPerp to OrderChange.Cancelled,
            // The order is already closed when it is first seen. The stream reports it as opened,
            // and then how it closed.
            btcSpot to OrderChange.Opened,
            btcSpot to OrderChange.Filled,
            btcSpot to OrderChange.Cancelled)
    assertThat(updates[1].order).isEqualTo(updates[2].order)
  }

  @Test
  fun `a rejection carries Bybit's reason, and never opens`() {
    feed(
        NativeFeedSignal.Live,
        push(
            pushed(
                "o-1", BybitV5OrderStatus.Rejected, rejectReason = "EC_PostOnlyWillTakeLiquidity")),
        push(pushed("o-2", BybitV5OrderStatus.Rejected, rejectReason = "EC_NoError")),
        push(pushed("o-3", BybitV5OrderStatus.Rejected, rejectReason = "")),
        push(pushed("o-4", BybitV5OrderStatus.Rejected, rejectReason = null)))

    assertThat(updates().map { it.change })
        .containsExactly(
            OrderChange.Rejected("EC_PostOnlyWillTakeLiquidity", null),
            OrderChange.Rejected(null, null),
            OrderChange.Rejected(null, null),
            OrderChange.Rejected(null, null))
  }

  @Test
  fun `a change nothing else names is other, with Bybit's status for the order`() {
    feed(
        NativeFeedSignal.Live,
        push(pushed("o-1", BybitV5OrderStatus.New)),
        push(pushed("o-1", BybitV5OrderStatus.New, price = "61000")),
        // The same order with the price at another scale is not a change.
        push(pushed("o-1", BybitV5OrderStatus.New, price = "61000.00")))

    assertThat(updates().map { it.change })
        .containsExactly(OrderChange.Opened, OrderChange.Other("New"))
  }

  @Test
  fun `an order that was open when the stream opened does not open again`() {
    client.orders +=
        BybitV5Order(
            category = BybitProductType.linear,
            createdTime = "1700000000000",
            orderStatus = BybitV5OrderStatus.New,
            orderId = "o-1",
            symbol = "BTCUSDT",
            qty = bd("0.01"),
            side = BybitSideV5.Buy,
            price = bd("60000"),
            cumExecQty = BigDecimal.ZERO,
            orderType = BybitV5OrderType.Limit)
    feed(
        NativeFeedSignal.Live,
        push(pushed("o-1", BybitV5OrderStatus.PartiallyFilled, traded = "0.004")))

    val (sent, _) = collected(testObj.subscribeToOrders(account))

    assertThat((sent.first() as OrderStreamMessage.Reset).orders.map { it.id })
        .containsExactly("BTC-USDT-PERP::o-1")
    assertThat(sent.drop(1).map { (it as OrderStreamMessage.Update).change })
        .containsExactly(OrderChange.Filled)
  }

  @Test
  fun `the orders of one push are each in the market their symbol is listed as`() {
    feed(
        NativeFeedSignal.Live,
        push(
            pushed("o-1", BybitV5OrderStatus.New, symbol = "BTCPERP"),
            pushed("o-2", BybitV5OrderStatus.New, category = BybitProductType.spot),
            pushed(
                "o-3",
                BybitV5OrderStatus.New,
                category = BybitProductType.inverse,
                symbol = "BTCUSD")))

    assertThat(updates().map { it.order.instrument })
        .containsExactly(btcUsdcPerp, btcSpot, btcPerpInv)
  }

  @Test
  fun `a push Bybit's markets cannot place ends the stream as an upstream failure`() {
    feed(NativeFeedSignal.Live, push(pushed("o-1", BybitV5OrderStatus.New, symbol = "GONEUSDT")))
    val unlisted = collected(testObj.subscribeToOrders(account))
    feed(NativeFeedSignal.Live, push(pushed("o-1", BybitV5OrderStatus.New, category = null)))
    val uncategorised = collected(testObj.subscribeToOrders(account))

    assertThat(unlisted.second).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(uncategorised.second).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(unlisted.first).containsExactly(OrderStreamMessage.Reset(emptyList()))
  }

  @Test
  fun `the stream ends with what Bybit's feed ends with, and with what Bybit refuses the key with`() {
    client.accountFeed = {
      flow {
        emit(NativeFeedSignal.Live)
        throw bybitError(ErrorCodes.UNAVAILABLE, "The private stream was closed")
      }
    }
    val dropped = collected(testObj.subscribeToOrders(account))
    client.accountKey = "another"
    val refused = collected(testObj.subscribeToOrders(account))

    assertThat(dropped)
        .isEqualTo(listOf(OrderStreamMessage.Reset(emptyList())) to ErrorCodes.UNAVAILABLE)
    assertThat(refused).isEqualTo(emptyList<OrderStreamMessage>() to ErrorCodes.CREDENTIAL_REJECTED)
  }
}
