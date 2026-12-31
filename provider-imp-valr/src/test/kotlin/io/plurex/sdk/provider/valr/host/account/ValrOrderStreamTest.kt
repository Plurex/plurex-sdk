package io.plurex.sdk.provider.valr.host.account

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualByComparingTo
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.provider.valr.FakeValrClient
import io.plurex.sdk.provider.valr.FakeValrOrder
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.ValrExecutionHost
import io.plurex.sdk.provider.valr.client.ValrAccountSubMessage
import io.plurex.sdk.provider.valr.client.ValrAccountTrade
import io.plurex.sdk.provider.valr.client.ValrMarketSide
import io.plurex.sdk.provider.valr.client.ValrOrderTypes
import io.plurex.sdk.provider.valr.client.ValrStatusOrder
import io.plurex.sdk.provider.valr.client.ValrStatusTypes
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.collected
import io.plurex.sdk.provider.valr.host.orders.toOrder
import io.plurex.sdk.provider.valr.warmMarkets
import io.plurex.sdk.provider.valr.withMarkets
import java.math.BigDecimal
import kotlin.time.Instant
import kotlinx.coroutines.flow.flow
import org.junit.jupiter.api.Test

class ValrOrderStreamTest {
  private val account = Credential.ApiKey(VALR_ID, "key", "secret")
  private val btcUsdt = Instrument.Spot("BTC", "USDT")
  private val orderId = "BTC-USDT-SPOT::order-1"
  private val client = FakeValrClient().apply { withMarkets() }

  /** The host whose order stream is tested. */
  private val testObj = ValrExecutionHost(client, warmMarkets(client))

  private fun bd(value: String) = BigDecimal(value)

  /** A status push of a limit buy of 0.1 at 100, with [remaining] not yet traded. */
  private fun status(
      type: String,
      remaining: String,
      orderId: String = "order-1",
      orderType: String = ValrOrderTypes.LIMIT,
      price: String = "100",
      failedReason: String? = "too small".takeIf { type == ValrStatusTypes.FAILED } ?: "",
      pair: String = "BTCUSDT",
  ): NativeFeedSignal<ValrAccountSubMessage> =
      NativeFeedSignal.Message(
          ValrAccountSubMessage.OrderStatusUpdate(
              ValrStatusOrder(
                  orderId = orderId,
                  orderStatusType = type,
                  failedReason = failedReason,
                  currencyPair = pair,
                  originalPrice = bd(price),
                  remainingQuantity = bd(remaining),
                  originalQuantity = bd("0.1"),
                  orderSide = "buy",
                  orderType = orderType,
                  orderCreatedAt = "2026-10-30T00:00:00Z")))

  private fun valrTrade(id: String, quantity: String, fee: String, orderId: String = "order-1") =
      ValrAccountTrade(
          price = bd("100"),
          quantity = bd(quantity),
          currencyPair = "BTCUSDT",
          tradedAt = "2026-10-30T00:00:01Z",
          side = "buy",
          orderId = orderId,
          id = id,
          fee = bd(fee),
          feeCurrency = "USDT")

  private fun trade(id: String, quantity: String, fee: String, orderId: String = "order-1") =
      NativeFeedSignal.Message(
          ValrAccountSubMessage.NewAccountTrade(valrTrade(id, quantity, fee, orderId)))

  /** The order as VALR stores it, which the host's reads return. */
  private fun held(
      status: String,
      remaining: String,
      fee: String = "0",
      id: String = "order-1",
      failedReason: String? = null,
  ) =
      FakeValrOrder(
          id = id,
          pair = "BTCUSDT",
          side = ValrMarketSide.BUY,
          type = ValrOrderTypes.LIMIT,
          price = bd("100"),
          quantity = bd("0.1"),
          remaining = bd(remaining),
          status = status,
          createdAt = Instant.parse("2026-10-30T00:00:00Z"),
          failedReason = failedReason,
          averagePrice = bd("100"),
          totalFee = bd(fee))

  private fun feed(vararg signals: NativeFeedSignal<ValrAccountSubMessage>) {
    client.accountFeed = { flow { signals.forEach { emit(it) } } }
  }

  /** Sends [signals] on a live feed and returns the stream's updates after its reset. */
  private fun updates(
      vararg signals: NativeFeedSignal<ValrAccountSubMessage>
  ): List<OrderStreamMessage.Update> {
    feed(NativeFeedSignal.Live, *signals)
    return collected(testObj.subscribeToOrders(account)).first.drop(1).map {
      it as OrderStreamMessage.Update
    }
  }

  @Test
  fun `the stream opens with the account's open orders, read once VALR's feed is live`() {
    client.orders += held(ValrStatusTypes.PLACED, remaining = "0.1")
    feed(NativeFeedSignal.Live)

    val (sent, code) = collected(testObj.subscribeToOrders(account))

    val reset = sent.single() as OrderStreamMessage.Reset
    assertThat(reset.orders.map { it.id to it.state }).containsExactly(orderId to OrderState.LIVE)
    // The feed is opened first, and the open orders are read after that.
    assertThat(client.calls.first()).isEqualTo("subscribeToAccount")
    assertThat(client.calls.drop(1).toSet()).isEqualTo(setOf("openOrders", "symbolsToInstruments"))
    // VALR's feed ended, and the end of a stream is always an error.
    assertThat(code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `nothing is asked of VALR until the stream is collected`() {
    testObj.subscribeToOrders(account)

    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `fills come from trades whether a status or its trade arrives first, each counted once`() {
    val updates =
        updates(
            status(ValrStatusTypes.PLACED, remaining = "0.1"),
            status(ValrStatusTypes.PARTIALLY_FILLED, remaining = "0.06"),
            trade("t1", "0.04", fee = "0.1"),
            trade("t1", "0.04", fee = "0.1"),
            trade("t2", "0.06", fee = "0.2"),
            status(ValrStatusTypes.FILLED, remaining = "0"))

    assertThat(updates.map { it.change })
        .containsExactly(OrderChange.Opened, OrderChange.Filled, OrderChange.Filled)
    val (_, partial, full) = updates
    assertThat(partial.order.sizeTraded).isEqualByComparingTo(bd("0.04"))
    assertThat(partial.order.totalFees).containsExactly(AssetValue("USDT", bd("0.1")))
    assertThat(full.order.state).isEqualTo(OrderState.FILLED)
    assertThat(full.order.sizeTraded).isEqualByComparingTo(bd("0.1"))
    assertThat(full.order.averagePrice).isNotNull().isEqualByComparingTo(bd("100"))
    assertThat(full.order.totalFees).containsExactly(AssetValue("USDT", bd("0.3")))
    assertThat(updates.map { it.order.id }.distinct()).containsExactly(orderId)
    // Nothing more was read from VALR, because the trades had all the data.
    assertThat(client.calls.distinct())
        .containsExactly("subscribeToAccount", "openOrders", "symbolsToInstruments")
  }

  @Test
  fun `a closing status ahead of its trades takes the order's summary, and later trades change nothing`() {
    val summary = held(ValrStatusTypes.CANCELLED, remaining = "0.06", fee = "0.1")

    val updates =
        updates(
            status(ValrStatusTypes.PLACED, remaining = "0.1"),
            // VALR has already closed the order when it pushes the closing status.
            status(ValrStatusTypes.CANCELLED, remaining = "0.06").also { client.orders += summary },
            trade("t1", "0.04", fee = "0.1"))

    assertThat(updates.map { it.change })
        .containsExactly(OrderChange.Opened, OrderChange.Filled, OrderChange.Cancelled)
    assertThat(updates.last().order).isEqualTo(summary.toHistory().toOrder(btcUsdt))
    assertThat(updates.last().order.totalFees).containsExactly(AssetValue("USDT", bd("0.1")))
  }

  @Test
  fun `an order open with fills before the stream counts its earlier trades once`() {
    client.orders += held(ValrStatusTypes.PARTIALLY_FILLED, remaining = "0.06")
    val earlier = valrTrade("t1", "0.04", "0.1")
    client.trades = listOf(earlier)
    // The reset reads the order's trades. The next read of them includes the trade that was just
    // pushed.
    var reads = 0
    client.before = { call, _ ->
      if (call == "accountTradeHistory" && ++reads == 2)
          client.trades = listOf(valrTrade("t2", "0.02", "0.05"), earlier)
    }
    feed(NativeFeedSignal.Live, trade("t2", "0.02", fee = "0.05"))

    val (sent, _) = collected(testObj.subscribeToOrders(account))

    val seeded = (sent.first() as OrderStreamMessage.Reset).orders.single()
    assertThat(seeded.sizeTraded).isEqualByComparingTo(bd("0.04"))
    assertThat(seeded.totalFees).containsExactly(AssetValue("USDT", bd("0.1")))
    val filled = sent.drop(1).single() as OrderStreamMessage.Update
    assertThat(filled.change).isEqualTo(OrderChange.Filled)
    assertThat(filled.order.sizeTraded).isEqualByComparingTo(bd("0.06"))
    assertThat(filled.order.totalFees).containsExactly(AssetValue("USDT", bd("0.15")))
  }

  @Test
  fun `an order first seen through its trade is read in full, and a rejected one never opens`() {
    val filled = held(ValrStatusTypes.FILLED, remaining = "0", fee = "0.3")
    client.orders += filled
    client.orders +=
        held(ValrStatusTypes.FAILED, remaining = "0.1", id = "order-2", failedReason = "too small")

    val updates =
        updates(
            trade("t1", "0.1", fee = "0.3"),
            status(ValrStatusTypes.FILLED, remaining = "0"),
            status(ValrStatusTypes.FAILED, remaining = "0.1", orderId = "order-2"))

    assertThat(updates.map { it.change })
        .containsExactly(
            OrderChange.Opened, OrderChange.Filled, OrderChange.Rejected("too small", null))
    assertThat(updates[1].order).isEqualTo(filled.toHistory().toOrder(btcUsdt))
    assertThat(updates[2].order.id).isEqualTo("BTC-USDT-SPOT::order-2")
  }

  @Test
  fun `a closing status is the order's close, whatever a read of the order then shows`() {
    // VALR still shows the first order as working, as it was when the stream opened. It does not
    // know the second order.
    client.orders += held(ValrStatusTypes.PLACED, remaining = "0.1")

    val updates =
        updates(
            status(ValrStatusTypes.CANCELLED, remaining = "0.1"),
            status(ValrStatusTypes.PLACED, remaining = "0.1", orderId = "order-2"),
            status(ValrStatusTypes.EXPIRED, remaining = "0.1", orderId = "order-2"),
            // A late push for a closed order changes nothing.
            status(ValrStatusTypes.PLACED, remaining = "0.1"),
            trade("t9", "0.1", fee = "0.3", orderId = "order-2"))

    assertThat(updates.map { it.order.id.substringAfter("::") to it.change })
        .containsExactly(
            "order-1" to OrderChange.Cancelled,
            "order-2" to OrderChange.Opened,
            "order-2" to OrderChange.Cancelled)
    assertThat(updates.map { it.order.state })
        .containsExactly(OrderState.CANCELLED, OrderState.LIVE, OrderState.CANCELLED)
  }

  @Test
  fun `an order of a type the host does not know is left out, and the stream goes on`() {
    client.orders +=
        held(ValrStatusTypes.FILLED, remaining = "0", id = "swap-2")
            .copy(type = ValrOrderTypes.SIMPLE_SWAP)

    val updates =
        updates(
            status(
                ValrStatusTypes.FILLED,
                remaining = "0",
                orderId = "swap-1",
                orderType = ValrOrderTypes.SIMPLE_SWAP),
            // The trade makes the stream read the order, which the host cannot convert either.
            trade("t1", "0.1", fee = "0.3", orderId = "swap-2"),
            status(ValrStatusTypes.PLACED, remaining = "0.1"))

    assertThat(updates.map { it.order.id to it.change })
        .containsExactly(orderId to OrderChange.Opened)
  }

  @Test
  fun `a rejection and a change nothing else names carry VALR's words, and blank words are none`() {
    val updates =
        updates(
            status(ValrStatusTypes.FAILED, remaining = "0.1", orderId = "order-2"),
            status(
                ValrStatusTypes.FAILED, remaining = "0.1", orderId = "order-3", failedReason = ""),
            status(
                ValrStatusTypes.FAILED,
                remaining = "0.1",
                orderId = "order-4",
                failedReason = null),
            status(ValrStatusTypes.PLACED, remaining = "0.1"),
            status(ValrStatusTypes.ORDER_MODIFIED, remaining = "0.1", price = "101"),
            // The same order with the price at another scale is not a change.
            status(ValrStatusTypes.ORDER_MODIFIED, remaining = "0.1", price = "101.00"),
            // An order with a blank status counts as working, and the status text is left out.
            status(" ", remaining = "0.1", price = "102"))

    assertThat(updates.map { it.change })
        .containsExactly(
            OrderChange.Rejected("too small", null),
            OrderChange.Rejected(null, null),
            OrderChange.Rejected(null, null),
            OrderChange.Opened,
            OrderChange.Other("Order Modified"),
            OrderChange.Other(null))
  }

  @Test
  fun `a push of every open order changes each, and an order open before the stream does not open again`() {
    val resting = held(ValrStatusTypes.PLACED, remaining = "0.1")
    client.orders += resting
    feed(
        NativeFeedSignal.Live,
        NativeFeedSignal.Message(
            ValrAccountSubMessage.OpenOrdersUpdate(
                listOf(
                    resting
                        .copy(price = bd("101"), status = ValrStatusTypes.ORDER_MODIFIED)
                        .toOpen(),
                    resting.copy(id = "order-2").toOpen()))),
        // An empty list of open orders names no pair and changes nothing.
        NativeFeedSignal.Message(ValrAccountSubMessage.OpenOrdersUpdate(emptyList())))

    val (sent, _) = collected(testObj.subscribeToOrders(account))

    assertThat((sent.first() as OrderStreamMessage.Reset).orders.map { it.id })
        .containsExactly(orderId)
    assertThat(
            sent.drop(1).map { (it as OrderStreamMessage.Update).order.id to it.change },
        )
        .containsExactly(
            orderId to OrderChange.Other("Order Modified"),
            "BTC-USDT-SPOT::order-2" to OrderChange.Opened)
  }

  @Test
  fun `a push VALR's markets cannot place ends the stream as an upstream failure`() {
    feed(
        NativeFeedSignal.Live, status(ValrStatusTypes.PLACED, remaining = "0.1", pair = "GONEUSDT"))

    val unlisted = collected(testObj.subscribeToOrders(account))

    assertThat(unlisted)
        .isEqualTo(listOf(OrderStreamMessage.Reset(emptyList())) to ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `each collection of the stream follows its orders afresh`() {
    client.orders += held(ValrStatusTypes.CANCELLED, remaining = "0.1")
    feed(
        NativeFeedSignal.Live,
        status(ValrStatusTypes.PLACED, remaining = "0.1"),
        status(ValrStatusTypes.CANCELLED, remaining = "0.1"))
    val stream = testObj.subscribeToOrders(account)

    val first = collected(stream)
    val second = collected(stream)

    assertThat(first.first.size).isEqualTo(3)
    assertThat(second).isEqualTo(first)
  }

  @Test
  fun `the stream ends with what VALR's feed ends with, and with what VALR refuses the key with`() {
    client.accountFeed = {
      flow {
        emit(NativeFeedSignal.Live)
        throw valrError(ErrorCodes.UNAVAILABLE, "The private stream was closed")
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
