package io.plurex.sdk.provider.valr.host.orders

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualByComparingTo
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderOrigin
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.TimeBound
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.provider.valr.FakeValrClient
import io.plurex.sdk.provider.valr.FakeValrOrder
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.client.*
import io.plurex.sdk.provider.valr.client.valrStatusError
import io.plurex.sdk.provider.valr.valrAccountTradeFixture
import io.plurex.sdk.provider.valr.valrRefusal
import io.plurex.sdk.provider.valr.warmMarkets
import io.plurex.sdk.provider.valr.withMarkets
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrOrdersTest {
  private val account = Credential.ApiKey(VALR_ID, "key", "secret")
  private val spot = Instrument.Spot("BTC", "USDT")
  private val zar = Instrument.Spot("BTC", "ZAR")
  private val perp = Instrument.Perp("BTC", "USDT")
  private val now = Instant.parse("2026-10-28T00:00:00Z")
  private val placedAt = now - 1.minutes
  private val clock =
      object : Clock {
        override fun now(): Instant = now
      }

  private val client =
      FakeValrClient().apply {
        withMarkets()
        now = { placedAt }
      }
  private val testObj = ValrOrders(client, warmMarkets(client), clock)

  private fun bd(value: String) = BigDecimal(value)

  /** Creates cursors in the format of the listing of all fills. */
  private val everyFill = ListingCursors("fills", 2)
  private val tradedAt = Instant.parse("2025-07-04T08:38:13.407Z")
  private val tradedMillis = tradedAt.toEpochMilliseconds().toString()
  private val marketFills = ListingCursors("fills-in-market", 2)

  private fun errorOf(call: suspend () -> Any?): ExecutionError? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)?.error

  private fun codeOf(call: suspend () -> Any?): String? = errorOf(call)?.code

  private fun CancelResult.code(): String? = (this as? CancelResult.Failed)?.error?.code

  /** The calls made to VALR since the markets were loaded. */
  private fun accountCalls() = client.calls

  private val limit =
      NewOrder.Limit(
          size = bd("0.1"), price = bd("50000"), timeInForce = LimitOrderTif.GTC, postOnly = false)
  private val limitOrder =
      NewOrder(instrument = spot, side = OrderSide.BUY, reduceOnly = false, type = limit)
  private val marketOrder =
      limitOrder.copy(type = NewOrder.Market(MarketSizing.Size(bd("0.1")), MarketOrderTif.IOC))
  private val stopOrder =
      limitOrder.copy(
          type =
              NewOrder.TriggerLimit(
                  size = bd("0.1"),
                  price = bd("51000"),
                  timeInForce = LimitOrderTif.GTC,
                  postOnly = false,
                  trigger = Trigger(bd("50500"), TriggerCondition.REF_PRICE_GTE)))

  /** An order that the fake stores. It rests unless a test says otherwise. */
  private fun held(
      id: String,
      pair: String = "BTCUSDT",
      status: String = ValrStatusTypes.PLACED,
      customerOrderId: String? = null,
      createdAt: Instant = placedAt,
      type: String = ValrOrderTypes.LIMIT,
  ) =
      FakeValrOrder(
          id = id,
          pair = pair,
          side = ValrMarketSide.BUY,
          type = type,
          price = bd("50000"),
          quantity = bd("0.1"),
          status = status,
          customerOrderId = customerOrderId,
          createdAt = createdAt)

  @Test
  fun `an order's ID is its market's name and VALR's ID, and reads back`() {
    assertThat("abc-1".toOrderId(perp)).isEqualTo("BTC-USDT-PERP::abc-1")
    assertThat(parseOrderId("BTC-USDT-PERP::abc-1")).isEqualTo(ValrOrderId(perp, "abc-1"))
    assertThat(parseOrderId("BTC-ZAR-SPOT::a::b")).isEqualTo(ValrOrderId(zar, "a::b"))
    for (notAnId in
        listOf("abc-1", "BTC-ZAR-SPOT::", "BTCZAR::1", "BTC-USD-PERPINV::1", "::1", "BTC-ZAR::1")) {
      assertThat(parseOrderId(notAnId), name = notAnId).isNull()
    }
  }

  @Test
  fun `a limit order is placed as it is stated, and answered as VALR shows it`() {
    val accepted = runBlocking { testObj.submit(account, limitOrder.copy(clientOrderId = "mine")) }

    assertThat(client.limits)
        .containsExactly(
            ValrLimitOrderNew(
                side = ValrMarketSide.BUY,
                quantity = bd("0.1"),
                price = bd("50000"),
                pair = "BTCUSDT",
                postOnly = false,
                customerOrderId = "mine",
                timeInForce = ValrTimeInForce.GTC,
                reduceOnly = null,
                allowMargin = null))
    assertThat(accepted)
        .isEqualTo(
            Order(
                id = "BTC-USDT-SPOT::1",
                createdAt = placedAt,
                side = OrderSide.BUY,
                instrument = spot,
                state = OrderState.LIVE,
                sizeTraded = bd("0.0"),
                clientOrderId = "mine",
                origin = OrderOrigin.User,
                // Spot has no reduce only, so it is known to be off. VALR does not report the other
                // options.
                reduceOnly = false,
                type = Order.Limit(bd("0.1"), bd("50000"), timeInForce = null, postOnly = null)))
    assertThat(accountCalls()).containsExactly("submitLimitOrder", "orderStatus")
  }

  @Test
  fun `a limit order's time in force and post only are sent as stated`() {
    runBlocking {
      testObj.submit(account, limitOrder.copy(type = limit.copy(timeInForce = LimitOrderTif.FOK)))
      testObj.submit(account, limitOrder.copy(type = limit.copy(timeInForce = LimitOrderTif.IOC)))
      val postOnly = testObj.submit(account, limitOrder.copy(type = limit.copy(postOnly = true)))

      // VALR has a separate order type for post only, and the option is read back from it.
      assertThat((postOnly.type as Order.Limit).postOnly).isEqualTo(true)
      assertThat(
              (testObj.get(account, OrderIdentifier.ById(postOnly.id)).type as Order.Limit)
                  .postOnly)
          .isEqualTo(true)
    }

    assertThat(client.limits.map { it.timeInForce })
        .containsExactly(ValrTimeInForce.FOK, ValrTimeInForce.IOC, ValrTimeInForce.GTC)
    assertThat(client.limits.map { it.postOnly }).containsExactly(false, false, true)
  }

  @Test
  fun `a perpetual's order states reduce only either way, and spot states none`() {
    val perpOrder = limitOrder.copy(instrument = perp)
    runBlocking {
      val open = testObj.submit(account, perpOrder)
      val reducing = testObj.submit(account, perpOrder.copy(reduceOnly = true))
      testObj.submit(account, limitOrder)

      // VALR reports reduce only in the name of the type, and only if it is set.
      assertThat(open.reduceOnly).isNull()
      assertThat(reducing.reduceOnly).isEqualTo(true)
      assertThat(testObj.get(account, OrderIdentifier.ById(reducing.id)).reduceOnly).isEqualTo(true)
    }

    assertThat(client.limits.map { it.reduceOnly }).containsExactly(false, true, null)
    assertThat(client.limits.map { it.pair })
        .containsExactly("BTCUSDTPERP", "BTCUSDTPERP", "BTCUSDT")
  }

  @Test
  fun `an order VALR accepts and then fails is refused with VALR's reason`() {
    client.failing = { "Post only cancelled as it would have matched" }

    val error = errorOf { testObj.submit(account, limitOrder) }

    assertThat(error?.code).isEqualTo(ErrorCodes.REJECTED)
    assertThat(error?.nativeDescription).isEqualTo("Post only cancelled as it would have matched")
    // Without a client order ID there is no need to read the open orders.
    assertThat(accountCalls()).containsExactly("submitLimitOrder", "orderStatus")
  }

  @Test
  fun `a failed order whose client order ID an open order carries is a duplicate`() {
    client.orders += held("existing", customerOrderId = "client-1")
    client.failing = { "Some Reason" }

    assertThat(codeOf { testObj.submit(account, limitOrder.copy(clientOrderId = "client-1")) })
        .isEqualTo(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID)
    assertThat(codeOf { testObj.submit(account, limitOrder.copy(clientOrderId = "client-2")) })
        .isEqualTo(ErrorCodes.REJECTED)
    assertThat(codeOf { testObj.submit(account, marketOrder.copy(clientOrderId = "client-1")) })
        .isEqualTo(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID)
  }

  @Test
  fun `an order that fails for want of balance is insufficient funds, and is not looked up`() {
    client.orders += held("existing", customerOrderId = "client-1")
    client.failing = { "Insufficient Balance" }

    assertThat(codeOf { testObj.submit(account, limitOrder.copy(clientOrderId = "client-1")) })
        .isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
    assertThat(codeOf { testObj.submit(account, marketOrder.copy(clientOrderId = "client-1")) })
        .isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
    assertThat(accountCalls().contains("openOrders")).isEqualTo(false)
  }

  @Test
  fun `an order VALR refuses outright is a duplicate only when an open order has its ID`() {
    client.orders += held("existing", customerOrderId = "client-1")
    client.before = { call, _ ->
      if (call == "submitLimitOrder") throw valrRefusal("Invalid Request")
    }

    val duplicate = errorOf { testObj.submit(account, limitOrder.copy(clientOrderId = "client-1")) }
    assertThat(duplicate?.code).isEqualTo(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID)
    assertThat(duplicate?.nativeDescription).isEqualTo("Invalid Request")
    assertThat(codeOf { testObj.submit(account, limitOrder.copy(clientOrderId = "client-2")) })
        .isEqualTo(ErrorCodes.REJECTED)
    assertThat(codeOf { testObj.submit(account, limitOrder) }).isEqualTo(ErrorCodes.REJECTED)

    // A refusal for lack of balance, and a failure that is not a refusal, are passed on unchanged.
    client.calls.clear()
    for (failure in
        listOf(
            valrStatusError(400, """{"message":"Insufficient Balance"}"""),
            valrError(ErrorCodes.UPSTREAM_TIMEOUT, "VALR did not answer in time"))) {
      client.before = { call, _ -> if (call == "submitLimitOrder") throw failure }
      val thrown =
          runCatching {
                runBlocking { testObj.submit(account, limitOrder.copy(clientOrderId = "client-1")) }
              }
              .exceptionOrNull()
      assertThat(thrown).isEqualTo(failure)
    }
    assertThat(accountCalls()).containsExactly("submitLimitOrder", "submitLimitOrder")
  }

  @Test
  fun `a new order VALR does not show yet is asked for again`() {
    var asked = 0
    client.before = { call, _ ->
      if (call == "orderStatus" && asked++ == 0) throw valrRefusal("Invalid Order")
    }

    val accepted = runBlocking { testObj.submit(account, limitOrder) }

    assertThat(accepted.state).isEqualTo(OrderState.LIVE)
    assertThat(accountCalls()).containsExactly("submitLimitOrder", "orderStatus", "orderStatus")
  }

  @Test
  fun `an accepted order whose outcome cannot be read is answered as accepted, pending`() {
    client.before = { call, _ ->
      if (call == "orderStatus" || call == "orderHistorySummary")
          throw valrError(ErrorCodes.RATE_LIMITED, "VALR rate limited the request")
    }

    val orders = runBlocking {
      listOf(
          testObj.submit(account, limitOrder.copy(clientOrderId = "mine")),
          testObj.submit(account, marketOrder),
          testObj.submit(account, stopOrder))
    }

    assertThat(orders.map { it.id })
        .containsExactly("BTC-USDT-SPOT::1", "BTC-USDT-SPOT::2", "BTC-USDT-SPOT::3")
    assertThat(orders.map { it.state }.distinct()).containsExactly(OrderState.PENDING)
    assertThat(orders[0])
        .isEqualTo(
            Order(
                id = "BTC-USDT-SPOT::1",
                createdAt = now,
                side = OrderSide.BUY,
                instrument = spot,
                state = OrderState.PENDING,
                sizeTraded = BigDecimal.ZERO,
                clientOrderId = "mine",
                origin = OrderOrigin.User,
                type = Order.Limit(bd("0.1"), bd("50000"))))
    assertThat(client.orders).hasSize(3)
  }

  @Test
  fun `a limit order that closed at once is answered from VALR's history`() {
    client.before = { call, _ ->
      if (call == "orderStatus")
          client.orders[0] =
              client.orders[0].copy(
                  status = ValrStatusTypes.FILLED,
                  remaining = BigDecimal.ZERO,
                  averagePrice = bd("49990"),
                  totalFee = bd("0.0001"),
                  feeCurrency = "BTC")
    }

    val accepted = runBlocking {
      testObj.submit(account, limitOrder.copy(type = limit.copy(timeInForce = LimitOrderTif.IOC)))
    }

    assertThat(accepted.state).isEqualTo(OrderState.FILLED)
    assertThat(accepted.sizeTraded).isEqualByComparingTo(bd("0.1"))
    assertThat(accepted.averagePrice).isEqualTo(bd("49990"))
    assertThat(accepted.totalFees).containsExactly(AssetValue("BTC", bd("0.0001")))
    assertThat(accepted.origin).isEqualTo(OrderOrigin.User)
    assertThat(accountCalls())
        .containsExactly("submitLimitOrder", "orderStatus", "orderHistorySummary")
  }

  @Test
  fun `a market order is sized as stated, and answered from VALR's history`() {
    val accepted = runBlocking {
      testObj.submit(account, marketOrder.copy(side = OrderSide.SELL, clientOrderId = "mine"))
    }

    assertThat(client.markets)
        .containsExactly(
            ValrMarketOrderNew(
                pair = "BTCUSDT",
                side = ValrMarketSide.SELL,
                baseAmount = bd("0.1"),
                quoteAmount = null,
                customerOrderId = "mine",
                timeInForce = ValrTimeInForce.IOC,
                reduceOnly = null,
                allowMargin = null))
    assertThat(accepted.id).isEqualTo("BTC-USDT-SPOT::1")
    assertThat(accepted.side).isEqualTo(OrderSide.SELL)
    assertThat(accepted.state).isEqualTo(OrderState.FILLED)
    assertThat(accepted.sizeTraded).isEqualByComparingTo(bd("0.1"))
    assertThat(accepted.averagePrice).isEqualTo(bd("60000"))
    assertThat(accepted.clientOrderId).isEqualTo("mine")
    assertThat(accepted.type).isEqualTo(Order.Market(MarketSizing.Size(bd("0.1"))))
    assertThat(accountCalls()).containsExactly("submitMarketOrder", "orderHistorySummary")
  }

  @Test
  fun `a spot market order by notional is sent as a quote amount, and reads back as one`() {
    val byNotional =
        marketOrder.copy(
            type = NewOrder.Market(MarketSizing.Notional(bd("120")), MarketOrderTif.FOK))

    val accepted = runBlocking { testObj.submit(account, byNotional) }

    val sent = client.markets.single()
    assertThat(sent.quoteAmount).isEqualTo(bd("120"))
    assertThat(sent.baseAmount).isNull()
    assertThat(sent.timeInForce).isEqualTo(ValrTimeInForce.FOK)
    assertThat(accepted.sizeTraded).isEqualByComparingTo(bd("0.002"))
    assertThat(accepted.type).isEqualTo(Order.Market(MarketSizing.Notional(bd("120"))))
  }

  @Test
  fun `a perpetual's market order states reduce only`() {
    runBlocking {
      val reducing = testObj.submit(account, marketOrder.copy(instrument = perp, reduceOnly = true))
      testObj.submit(account, marketOrder.copy(instrument = perp))

      assertThat(reducing.reduceOnly).isEqualTo(true)
    }

    assertThat(client.markets.map { it.reduceOnly }).containsExactly(true, false)
  }

  @Test
  fun `a market order VALR fails is refused with VALR's reason`() {
    client.failing = { "Failed for a reason" }

    val error = errorOf { testObj.submit(account, marketOrder) }

    assertThat(error?.code).isEqualTo(ErrorCodes.REJECTED)
    assertThat(error?.nativeDescription).isEqualTo("Failed for a reason")
  }

  @Test
  fun `an order that failed after it had traded in part is answered, not refused`() {
    client.failing = { "Failed for a reason" }
    client.tradedBeforeFailing = BigDecimal("0.0001")

    for (order in listOf(limitOrder, marketOrder)) {
      val answered = runBlocking { testObj.submit(account, order) }

      assertThat(answered.state).isEqualTo(OrderState.REJECTED)
      assertThat(answered.sizeTraded.compareTo(BigDecimal("0.0001"))).isEqualTo(0)
    }
  }

  @Test
  fun `an order that failed after it had traded in part is answered though its history cannot be read`() {
    client.failing = { "Failed for a reason" }
    client.tradedBeforeFailing = BigDecimal("0.0001")
    client.before = { call, _ -> if (call == "orderHistorySummary") throw valrStatusError(500, "") }

    val answered = runBlocking { testObj.submit(account, limitOrder) }

    assertThat(answered.state).isEqualTo(OrderState.REJECTED)
    assertThat(answered.sizeTraded.compareTo(BigDecimal("0.0001"))).isEqualTo(0)
  }

  @Test
  fun `a stop limit order is a stop loss or a take profit by its side and its condition`() {
    fun stop(side: OrderSide, condition: TriggerCondition) =
        stopOrder.copy(
            side = side,
            type =
                (stopOrder.type as NewOrder.TriggerLimit).copy(
                    trigger = Trigger(bd("50500"), condition)))

    val accepted = runBlocking {
      listOf(
          testObj.submit(account, stop(OrderSide.BUY, TriggerCondition.REF_PRICE_GTE)),
          testObj.submit(account, stop(OrderSide.BUY, TriggerCondition.REF_PRICE_LTE)),
          testObj.submit(account, stop(OrderSide.SELL, TriggerCondition.REF_PRICE_LTE)),
          testObj.submit(account, stop(OrderSide.SELL, TriggerCondition.REF_PRICE_GTE)))
    }

    assertThat(client.stops.map { it.type })
        .containsExactly(
            ValrStopType.STOP_LOSS_LIMIT,
            ValrStopType.TAKE_PROFIT_LIMIT,
            ValrStopType.STOP_LOSS_LIMIT,
            ValrStopType.TAKE_PROFIT_LIMIT)
    assertThat(client.stops.first())
        .isEqualTo(
            ValrStopLimitOrderNew(
                side = ValrMarketSide.BUY,
                quantity = bd("0.1"),
                price = bd("51000"),
                stopPrice = bd("50500"),
                pair = "BTCUSDT",
                type = ValrStopType.STOP_LOSS_LIMIT,
                // A stop limit order has no post only option, so none is sent.
                postOnly = null,
                customerOrderId = null,
                timeInForce = ValrTimeInForce.GTC,
                reduceOnly = null,
                allowMargin = null))
    assertThat(accepted.first().state).isEqualTo(OrderState.LIVE)
    assertThat(accepted.first().type)
        .isEqualTo(
            Order.TriggerLimit(
                bd("0.1"), bd("51000"), Trigger(bd("50500"), TriggerCondition.REF_PRICE_GTE)))
    // Each order reads back with the condition it was placed with.
    val read = runBlocking { accepted.map { testObj.get(account, OrderIdentifier.ById(it.id)) } }
    assertThat(read.map { (it.type as Order.TriggerLimit).trigger })
        .containsExactly(
            Trigger(bd("50500"), TriggerCondition.REF_PRICE_GTE),
            Trigger(bd("50500"), TriggerCondition.REF_PRICE_LTE),
            Trigger(bd("50500"), TriggerCondition.REF_PRICE_LTE),
            Trigger(bd("50500"), TriggerCondition.REF_PRICE_GTE))
  }

  @Test
  fun `an order off its market's rules, or of a type the market does not take, is never sent`() {
    val stop = stopOrder.type as NewOrder.TriggerLimit
    val byNotional = NewOrder.Market(MarketSizing.Notional(bd("120")), MarketOrderTif.IOC)
    val refused =
        listOf(
            limitOrder.copy(type = limit.copy(size = bd("0.100000005"))) to
                ErrorCodes.VALIDATION_FAILED,
            limitOrder.copy(type = limit.copy(price = bd("50000.001"))) to
                ErrorCodes.VALIDATION_FAILED,
            limitOrder.copy(reduceOnly = true) to ErrorCodes.VALIDATION_FAILED,
            limitOrder.copy(positionEffect = PositionEffect.CLOSE) to ErrorCodes.VALIDATION_FAILED,
            // VALR's perpetuals can be sized only in the base asset.
            marketOrder.copy(instrument = perp, type = byNotional) to ErrorCodes.VALIDATION_FAILED,
            // VALR takes no post only option and no reference price for a stop limit order.
            stopOrder.copy(type = stop.copy(postOnly = true)) to ErrorCodes.VALIDATION_FAILED,
            stopOrder.copy(
                type =
                    stop.copy(
                        trigger = stop.trigger.copy(reference = TriggerReferencePrice.MARK))) to
                ErrorCodes.VALIDATION_FAILED,
            stopOrder.copy(instrument = perp) to ErrorCodes.NOT_SUPPORTED,
            limitOrder.copy(
                type =
                    NewOrder.TriggerMarket(
                        MarketSizing.Size(bd("0.1")), MarketOrderTif.IOC, stop.trigger)) to
                ErrorCodes.NOT_SUPPORTED,
            limitOrder.copy(instrument = Instrument.Spot("SOL", "USDT")) to ErrorCodes.NOT_FOUND,
        )

    for ((order, code) in refused) {
      assertThat(codeOf { testObj.submit(account, order) }, name = "$order").isEqualTo(code)
    }
    assertThat(accountCalls()).isEmpty()
  }

  @Test
  fun `an order is read by its ID, and one VALR has never held is not found`() {
    client.orders += held("abc", customerOrderId = "mine")

    val read = runBlocking { testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::abc")) }

    assertThat(read.id).isEqualTo("BTC-USDT-SPOT::abc")
    assertThat(read.state).isEqualTo(OrderState.LIVE)
    assertThat(read.clientOrderId).isEqualTo("mine")
    assertThat(read.createdAt).isEqualTo(placedAt)
    assertThat(read.origin).isNull()
    assertThat(read.type).isEqualTo(Order.Limit(bd("0.1"), bd("50000")))
    assertThat(accountCalls()).containsExactly("orderStatus")

    client.calls.clear()
    assertThat(codeOf { testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::none")) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    // The order is in a different pair from the one in the ID.
    assertThat(codeOf { testObj.get(account, OrderIdentifier.ById("BTC-ZAR-SPOT::abc")) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(accountCalls())
        .containsExactly("orderStatus", "orderHistorySummary", "orderStatus", "orderHistorySummary")
  }

  @Test
  fun `an ID this host could not have given is not found, and VALR is not asked`() {
    for (id in listOf("abc", "BTC-USDT-SPOT::", "BTC-USD-PERPINV::1", "nonsense::1")) {
      assertThat(codeOf { testObj.get(account, OrderIdentifier.ById(id)) }, name = id)
          .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
      assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ById(id)) }, name = id)
          .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    }
    assertThat(accountCalls()).isEmpty()
  }

  @Test
  fun `VALR's words for an order it does not know are not found too`() {
    client.before = { call, _ -> if (call == "orderStatus") throw valrRefusal("Invalid Order") }

    assertThat(codeOf { testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::none")) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `a failure to read an order is passed on, and is not an order that is not found`() {
    client.before = { _, _ -> throw valrError(ErrorCodes.RATE_LIMITED, "VALR rate limited") }

    assertThat(codeOf { testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::abc")) })
        .isEqualTo(ErrorCodes.RATE_LIMITED)
    assertThat(
            codeOf {
              testObj.getSeveral(account, OrderIdentifiers.ByIds(listOf("BTC-USDT-SPOT::abc")))
            })
        .isEqualTo(ErrorCodes.RATE_LIMITED)
  }

  @Test
  fun `a closed order is read from the history, with its fees and average price`() {
    client.orders +=
        held("abc", status = ValrStatusTypes.FILLED)
            .copy(
                remaining = BigDecimal.ZERO,
                averagePrice = bd("49990"),
                totalFee = bd("5"),
                feeCurrency = "USDT")

    val read = runBlocking { testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::abc")) }

    assertThat(read.state).isEqualTo(OrderState.FILLED)
    assertThat(read.sizeTraded).isEqualByComparingTo(bd("0.1"))
    assertThat(read.averagePrice).isEqualTo(bd("49990"))
    assertThat(read.totalFees).containsExactly(AssetValue("USDT", bd("5")))
    assertThat(accountCalls()).containsExactly("orderStatus", "orderHistorySummary")
  }

  @Test
  fun `an order's last change is at VALR's own time for it, and at no time where VALR gives none`() {
    val changedAt = placedAt + 1.minutes
    client.orders += held("working").copy(updatedAt = changedAt)
    client.orders += held("closed", status = ValrStatusTypes.CANCELLED).copy(updatedAt = changedAt)
    client.orders += held("untimed")

    fun read(id: String) = runBlocking {
      testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::$id"))
    }
    val open = runBlocking { testObj.listOpen(account, OrdersScope.Global, null) }.items
    val closed =
        runBlocking {
              testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.ByInstrument(spot)), null)
            }
            .items

    // The status of a working order, the history of a closed order, and each listing.
    assertThat(read("working").updatedAt).isEqualTo(changedAt)
    assertThat(read("closed").updatedAt).isEqualTo(changedAt)
    assertThat(open.single { it.id.endsWith("::working") }.updatedAt).isEqualTo(changedAt)
    assertThat(closed.single().updatedAt).isEqualTo(changedAt)
    assertThat(read("untimed").updatedAt).isNull()
    assertThat(open.single { it.id.endsWith("::untimed") }.updatedAt).isNull()
  }

  @Test
  fun `a placed order's last change is what VALR then shows, and none while it shows nothing`() {
    val changedAt = now + 1.minutes
    client.before = { call, _ ->
      if (call == "orderStatus") client.orders[0] = client.orders[0].copy(updatedAt = changedAt)
    }

    val shown = runBlocking { testObj.submit(account, limitOrder) }

    assertThat(shown.updatedAt).isEqualTo(changedAt)
  }

  @Test
  fun `an order VALR's status no longer has is found in its history`() {
    client.orders += held("abc", status = ValrStatusTypes.CANCELLED)
    client.before = { call, _ ->
      if (call == "orderStatus") throw valrStatusError(404, "", ErrorCodes.ORDER_NOT_FOUND)
    }

    val read = runBlocking { testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::abc")) }

    assertThat(read.state).isEqualTo(OrderState.CANCELLED)
    assertThat(read.averagePrice).isNull()
    assertThat(read.totalFees).isEmpty()
  }

  @Test
  fun `a partly traded live order takes its fees and average price from its own trades`() {
    client.orders += held("order-123", status = ValrStatusTypes.ACTIVE).copy(remaining = bd("0.05"))
    fun trade(id: String, orderId: String, price: String, quantity: String, fee: String) =
        valrAccountTradeFixture(
            id = id,
            orderId = orderId,
            price = price,
            quantity = quantity,
            fee = fee,
            feeCurrency = "USDT",
            tradedAt = now.toString())
    client.trades =
        listOf(
            trade("t1", "order-123", price = "50000", quantity = "0.02", fee = "1"),
            trade("t2", "other-order", price = "49000", quantity = "0.5", fee = "9"),
            trade("t3", "order-123", price = "50500", quantity = "0.03", fee = "1.5"),
            // This trade is from before the order was created, so it is not requested.
            trade("t0", "order-123", price = "1", quantity = "1", fee = "1")
                .copy(tradedAt = (placedAt - 1.minutes).toString()))

    val read = runBlocking {
      testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::order-123"))
    }

    assertThat(read.state).isEqualTo(OrderState.LIVE)
    assertThat(read.sizeTraded).isEqualByComparingTo(bd("0.05"))
    assertThat(read.averagePrice!!).isEqualByComparingTo(bd("50300"))
    assertThat(read.totalFees).isEqualTo(listOf(AssetValue("USDT", bd("2.5"))))
    val asked = client.tradesRequests.single()
    assertThat(asked.market).isEqualTo(spot)
    assertThat(asked.startTime).isEqualTo(placedAt)
    assertThat(asked.limit).isEqualTo(100)
  }

  @Test
  fun `an order is read by the caller's ID within its market, and not without one`() {
    client.orders += held("abc", pair = "BTCUSDTPERP", customerOrderId = "mine")

    val read = runBlocking {
      testObj.get(account, OrderIdentifier.ByClientOrderIdForInstrument(perp, "mine"))
    }

    assertThat(read.id).isEqualTo("BTC-USDT-PERP::abc")
    assertThat(read.instrument).isEqualTo(perp)
    assertThat(
            codeOf {
              testObj.get(account, OrderIdentifier.ByClientOrderIdForInstrument(spot, "mine"))
            })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(codeOf { testObj.get(account, OrderIdentifier.ByClientOrderId("mine")) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(
            codeOf {
              testObj.get(
                  account,
                  OrderIdentifier.ByClientOrderIdForInstrument(
                      Instrument.PerpInv("BTC", "USD"), "mine"))
            })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
  }

  @Test
  fun `an order of a type this host does not know cannot be read, and is left out of a listing`() {
    client.orders +=
        held("swap", status = ValrStatusTypes.FILLED, type = ValrOrderTypes.SIMPLE_SWAP)
    client.orders += held("abc", status = ValrStatusTypes.CANCELLED)

    assertThat(codeOf { testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::swap")) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    val closed = runBlocking {
      testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.Global), null)
    }
    assertThat(closed.items.map { it.id }).containsExactly("BTC-USDT-SPOT::abc")
  }

  @Test
  fun `a stop order VALR gives no stop price cannot be used, and is given no price of the host's own`() {
    client.orders += held("stop-1", type = ValrOrderTypes.STOP_LOSS_LIMIT)

    assertThat(codeOf { testObj.get(account, OrderIdentifier.ById("BTC-USDT-SPOT::stop-1")) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(codeOf { testObj.listOpen(account, OrdersScope.Global, null) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `an open order VALR gives no size, or nothing of what is left of it, cannot be used`() {
    val open = held("order-1").toOpen()

    val unsized = open.copy(originalQuantity = null, quantity = null)
    val unknownLeft = open.copy(remainingQuantity = null)
    for (unusable in listOf(unsized, unknownLeft)) {
      val thrown = runCatching { unusable.toOrder(spot) }.exceptionOrNull()
      assertThat((thrown as? ExecutionHostException)?.error?.code)
          .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    }
    // If the original quantity is absent, the quantity in VALR's stream is the order's size.
    val pushed = open.copy(originalQuantity = null, quantity = bd("0.1")).toOrder(spot)
    assertThat(pushed.type).isEqualTo(Order.Limit(bd("0.1"), bd("50000")))
    assertThat(pushed.sizeTraded).isEqualByComparingTo(bd("0"))
  }

  @Test
  fun `several orders are read one by one, and one that is not known is left out`() {
    client.orders += held("a", customerOrderId = "mine")
    client.orders += held("b")

    val byIds = runBlocking {
      testObj.getSeveral(
          account,
          OrderIdentifiers.ByIds(
              listOf("BTC-USDT-SPOT::b", "BTC-USDT-SPOT::none", "nonsense", "BTC-USDT-SPOT::a")))
    }
    val byClientIds = runBlocking {
      testObj.getSeveral(
          account, OrderIdentifiers.ByClientOrderIdsForInstrument(spot, listOf("other", "mine")))
    }

    assertThat(byIds.map { it.id }).containsExactly("BTC-USDT-SPOT::b", "BTC-USDT-SPOT::a")
    assertThat(byClientIds.map { it.id }).containsExactly("BTC-USDT-SPOT::a")
    assertThat(
            codeOf {
              testObj.getSeveral(account, OrderIdentifiers.ByClientOrderIds(listOf("mine")))
            })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
  }

  @Test
  fun `the open orders are one page, newest first, of every market or of one`() {
    client.orders += held("old", createdAt = placedAt - 2.minutes)
    client.orders += held("new", pair = "BTCUSDTPERP", customerOrderId = "mine")
    client.orders += held("mid", createdAt = placedAt - 1.minutes, type = "something-new")
    client.orders += held("gone", status = ValrStatusTypes.CANCELLED)

    val all = runBlocking { testObj.listOpen(account, OrdersScope.Global, null) }
    val inSpot = runBlocking { testObj.listOpen(account, OrdersScope.ByInstrument(spot), null) }

    assertThat(all.nextCursor).isNull()
    assertThat(all.items.map { it.id })
        .containsExactly("BTC-USDT-PERP::new", "BTC-USDT-SPOT::mid", "BTC-USDT-SPOT::old")
    assertThat(all.items.first().clientOrderId).isEqualTo("mine")
    assertThat(all.items.first().state).isEqualTo(OrderState.LIVE)
    // Every open order rests, so an order with an unknown type is read as a limit order.
    assertThat(all.items[1].type).isEqualTo(Order.Limit(bd("0.1"), bd("50000")))
    assertThat(all.items[1].reduceOnly).isNull()
    assertThat(inSpot.items.map { it.id })
        .containsExactly("BTC-USDT-SPOT::mid", "BTC-USDT-SPOT::old")
    assertThat(codeOf { testObj.listOpen(account, OrdersScope.Global, "1") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `an open order in a pair VALR lists nowhere fails the listing`() {
    client.orders += held("new", pair = "NEWUSDT")

    assertThat(codeOf { testObj.listOpen(account, OrdersScope.Global, null) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(client.calls.count { it == "refreshSymbolsToInstruments" }).isEqualTo(1)
  }

  @Test
  fun `closed orders after a time follow every offset page with a pinned upper bound`() {
    val after = now - 10.days
    repeat(230) { i ->
      client.orders +=
          held("order-$i", status = ValrStatusTypes.CANCELLED, createdAt = now - (i * 30).minutes)
    }
    val query = ClosedOrdersQuery(OrdersScope.Global, TimeBound.After(after))

    val orders = mutableListOf<Order>()
    var cursor: String? = null
    do {
      val page = runBlocking { testObj.listClosed(account, query, cursor) }
      orders += page.items
      cursor = page.nextCursor
    } while (cursor != null)

    assertThat(orders.map { it.id }).isEqualTo((0 until 230).map { "BTC-USDT-SPOT::order-$it" })
    assertThat(orders.map { it.state }.distinct()).containsExactly(OrderState.CANCELLED)
    assertThat(client.historyRequests.map { it.skip }).containsExactly(0, 100, 200)
    assertThat(client.historyRequests.map { it.endTime }.distinct()).containsExactly(now)
    assertThat(client.historyRequests.map { it.startTime }.distinct()).containsExactly(after)
    assertThat(client.historyRequests.map { it.limit }.distinct()).containsExactly(100)
    assertThat(client.historyRequests.first().statuses)
        .isEqualTo(listOf("FILLED", "CANCELLED", "FAILED"))
    // Every order here was cancelled with nothing traded. VALR lists those if statuses are given,
    // and refuses its two flags together with statuses.
    assertThat(
            client.historyRequests
                .map { it.excludeFailures to it.showZeroVolumeCancels }
                .distinct())
        .containsExactly(null to null)
  }

  @Test
  fun `closed orders are those of one market, up to a time, and never one still working`() {
    client.orders += held("early", status = ValrStatusTypes.FILLED, createdAt = now - 3.days)
    client.orders += held("late", status = ValrStatusTypes.CANCELLED, createdAt = now - 1.days)
    client.orders += held("open", createdAt = now - 3.days)
    client.orders +=
        held("other", pair = "BTCZAR", status = ValrStatusTypes.FAILED, createdAt = now - 3.days)

    val inSpot = runBlocking {
      testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.ByInstrument(spot)), null)
    }
    val before = runBlocking {
      testObj.listClosed(
          account, ClosedOrdersQuery(OrdersScope.Global, TimeBound.Before(now - 2.days)), null)
    }

    assertThat(inSpot.items.map { it.id })
        .containsExactly("BTC-USDT-SPOT::late", "BTC-USDT-SPOT::early")
    assertThat(inSpot.nextCursor).isNull()
    assertThat(before.items.map { it.id })
        .containsExactly("BTC-USDT-SPOT::early", "BTC-ZAR-SPOT::other")
    assertThat(before.items.map { it.state })
        .containsExactly(OrderState.FILLED, OrderState.REJECTED)
    assertThat(client.historyRequests.map { it.market }).containsExactly(spot, null)
    assertThat(client.historyRequests.map { it.endTime }).containsExactly(now, now - 2.days)
  }

  @Test
  fun `a cursor that was not given out is refused`() {
    val query = ClosedOrdersQuery(OrdersScope.Global)
    val closed = ListingCursors("closed-orders", 3)
    val millis = now.toEpochMilliseconds().toString()
    val notIssued =
        listOf(
            "x",
            "1",
            "100:$millis",
            " ",
            // An invalid count or time, and a cursor of another listing.
            closed.encode("-1", millis, "* - -"),
            closed.encode("x", millis, "* - -"),
            closed.encode("100", "x", "* - -"),
            everyFill.encode(tradedMillis, "100"))
    for (cursor in notIssued) {
      assertThat(codeOf { testObj.listClosed(account, query, cursor) }, name = cursor)
          .isEqualTo(ErrorCodes.INVALID_REQUEST)
    }
    assertThat(codeOf { testObj.listFills(account, FillsQuery.ByInstrument(spot), "x") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { testObj.listFills(account, FillsQuery.ByInstrument(spot), "-1") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(accountCalls()).isEmpty()
  }

  @Test
  fun `a cursor of closed orders is of the query it was given out for, and of no other`() {
    repeat(150) { i ->
      client.orders +=
          held("order-$i", status = ValrStatusTypes.CANCELLED, createdAt = now - (i * 30).minutes)
    }
    val every = ClosedOrdersQuery(OrdersScope.Global)
    val issued = runBlocking { testObj.listClosed(account, every, null) }.nextCursor!!
    client.calls.clear()

    val others =
        listOf(
            ClosedOrdersQuery(OrdersScope.ByInstrument(spot)),
            ClosedOrdersQuery(OrdersScope.Global, TimeBound.Before(now)),
            ClosedOrdersQuery(OrdersScope.Global, TimeBound.After(now - 10.days)))
    for (other in others) {
      assertThat(codeOf { testObj.listClosed(account, other, issued) }, name = "$other")
          .isEqualTo(ErrorCodes.INVALID_REQUEST)
    }
    assertThat(accountCalls()).isEmpty()
    // With its own query, the cursor returns the next page.
    assertThat(runBlocking { testObj.listClosed(account, every, issued) }.items).hasSize(50)
  }

  @Test
  fun `the fills of every market are paged by the time of the last trade seen`() {
    client.trades =
        listOf(valrAccountTradeFixture("trade-before")) +
            List(100) { valrAccountTradeFixture("trade-$it") } +
            valrAccountTradeFixture("trade-100", fee = "0")

    val page = runBlocking {
      testObj.listFills(account, FillsQuery.Global, everyFill.encode(tradedMillis, "1"))
    }

    assertThat(page.items).hasSize(100)
    val fill = page.items.first()
    assertThat(fill.id).isEqualTo("trade-0")
    assertThat(fill.instrument).isEqualTo(spot)
    assertThat(fill.orderId).isEqualTo("BTC-USDT-SPOT::order-1")
    assertThat(fill.side).isEqualTo(OrderSide.BUY)
    assertThat(fill.price).isEqualTo(bd("50000"))
    assertThat(fill.size).isEqualTo(bd("0.25"))
    assertThat(fill.fees).containsExactly(AssetValue("BTC", bd("0.0001")))
    assertThat(fill.executedAt).isEqualTo(Instant.parse("2025-07-04T08:38:13.407Z"))
    // VALR does not report who was the maker.
    assertThat(fill.role).isNull()
    assertThat(page.nextCursor).isEqualTo(everyFill.encode(tradedMillis, "101"))

    val last = runBlocking { testObj.listFills(account, FillsQuery.Global, page.nextCursor) }
    assertThat(last.items.map { it.id }).containsExactly("trade-100")
    // A fee of zero is left out.
    assertThat(last.items.single().fees).isEmpty()
    assertThat(last.nextCursor).isNull()
    assertThat(client.tradesRequests.map { it.endTime to it.skip })
        .containsExactly(tradedAt to 1, tradedAt to 101)
  }

  @Test
  fun `fills in a pair listed since the symbols were cached are found, and never dropped`() {
    val eth = Instrument.Spot("ETH", "USDT")
    client.refreshedSymbols = mapOf("BTCUSDT" to spot, "ETHUSDT" to eth)

    client.trades = listOf(valrAccountTradeFixture("trade-1", pair = "ETHUSDT"))
    assertThat(
            runBlocking { testObj.listFills(account, FillsQuery.Global, null) }
                .items
                .single()
                .instrument)
        .isEqualTo(eth)

    client.trades = listOf(valrAccountTradeFixture("trade-2", pair = "NEWUSDT"))
    assertThat(codeOf { testObj.listFills(account, FillsQuery.Global, null) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `the fills of one market are paged by offset`() {
    client.trades =
        List(250) { valrAccountTradeFixture("trade-$it") } +
            valrAccountTradeFixture("zar", pair = "BTCZAR")

    val first = runBlocking { testObj.listFills(account, FillsQuery.ByInstrument(spot), null) }
    val page = runBlocking {
      testObj.listFills(account, FillsQuery.ByInstrument(spot), first.nextCursor)
    }

    assertThat(first.nextCursor).isEqualTo(marketFills.encode("BTC-USDT-SPOT", "100"))
    assertThat(page.items).hasSize(100)
    assertThat(page.items.first().id).isEqualTo("trade-100")
    assertThat(page.nextCursor).isEqualTo(marketFills.encode("BTC-USDT-SPOT", "200"))
    val last = runBlocking {
      testObj.listFills(account, FillsQuery.ByInstrument(spot), page.nextCursor)
    }
    assertThat(last.items).hasSize(50)
    assertThat(last.nextCursor).isNull()
    assertThat(client.tradesRequests.map { it.market to it.skip })
        .containsExactly(spot to 0, spot to 100, spot to 200)
  }

  @Test
  fun `a cursor of fills is one its own listing gave out, and no other string reaches VALR`() {
    client.trades = List(150) { valrAccountTradeFixture("trade-$it") }
    val ofEvery = runBlocking { testObj.listFills(account, FillsQuery.Global, null) }.nextCursor!!
    val ofSpot =
        runBlocking { testObj.listFills(account, FillsQuery.ByInstrument(spot), null) }.nextCursor!!
    client.calls.clear()
    client.tradesRequests.clear()

    val every = FillsQuery.Global
    val inSpot = FillsQuery.ByInstrument(spot)
    val refused =
        listOf(
            // VALR's own ID of a trade, a blank text, and a text that is not an encoded cursor.
            every to "trade-99",
            every to " ",
            every to "not a cursor!",
            // Each listing's cursor used in the other listing, and one market's cursor used in
            // another market.
            every to ofSpot,
            inSpot to ofEvery,
            FillsQuery.ByInstrument(zar) to ofSpot,
            // An invalid count, and an issued cursor that was changed slightly.
            inSpot to marketFills.encode("BTC-USDT-SPOT", "-1"),
            inSpot to marketFills.encode("BTC-USDT-SPOT", "x"),
            every to "$ofEvery=",
            every to ofEvery.dropLast(1))
    for ((query, cursor) in refused) {
      assertThat(codeOf { testObj.listFills(account, query, cursor) }, name = "$query $cursor")
          .isEqualTo(ErrorCodes.INVALID_REQUEST)
    }
    assertThat(accountCalls()).isEmpty()
    assertThat(client.tradesRequests).isEmpty()
  }

  @Test
  fun `the fills of one order are not listed, and a trade with no side cannot be used`() {
    assertThat(
            codeOf { testObj.listFills(account, FillsQuery.ByOrderId("BTC-USDT-SPOT::1"), null) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(accountCalls()).isEmpty()

    client.trades = listOf(valrAccountTradeFixture("trade-1").copy(side = null))
    assertThat(codeOf { testObj.listFills(account, FillsQuery.Global, null) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `an open order is read and then cancelled in its pair`() {
    client.orders += held("order-123")

    runBlocking { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::order-123")) }

    assertThat(client.cancels).containsExactly(ValrOrderRequest("BTCUSDT", "order-123"))
    assertThat(client.orders.single().status).isEqualTo(ValrStatusTypes.CANCELLED)
    assertThat(accountCalls()).containsExactly("orderStatus", "cancelOrder")
  }

  @Test
  fun `cancelling a closed order is already closed, and a missing one not found, and VALR is not asked to`() {
    client.orders += held("done", status = ValrStatusTypes.FILLED)
    client.orders += held("failed", status = ValrStatusTypes.FAILED, customerOrderId = "mine")

    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::done")) })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(
            codeOf {
              testObj.cancel(account, OrderIdentifier.ByClientOrderIdForInstrument(spot, "mine"))
            })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::none")) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(
            codeOf {
              testObj.cancel(account, OrderIdentifier.ByClientOrderIdForInstrument(spot, "none"))
            })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(client.cancels).isEmpty()
  }

  @Test
  fun `an order VALR's status no longer has is still known closed from its history`() {
    client.orders += held("done", status = ValrStatusTypes.CANCELLED)
    client.before = { call, _ -> if (call == "orderStatus") throw valrRefusal("Invalid Order") }

    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::done")) })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(accountCalls()).containsExactly("orderStatus", "orderHistorySummary")
  }

  @Test
  fun `an order is cancelled by the caller's ID within its market`() {
    client.orders += held("abc", pair = "BTCUSDTPERP", customerOrderId = "mine")

    runBlocking {
      testObj.cancel(account, OrderIdentifier.ByClientOrderIdForInstrument(perp, "mine"))
    }

    assertThat(client.cancels)
        .containsExactly(ValrOrderRequest(pair = "BTCUSDTPERP", customerOrderId = "mine"))
    assertThat(accountCalls()).containsExactly("orderStatusByCustomerOrderId", "cancelOrder")
  }

  @Test
  fun `an order is cancelled by the caller's ID alone by finding its pair among the open orders`() {
    client.orders += held("abc", pair = "BTCZAR", customerOrderId = "mine")
    client.orders += held("done", status = ValrStatusTypes.FILLED, customerOrderId = "closed")

    runBlocking { testObj.cancel(account, OrderIdentifier.ByClientOrderId("mine")) }

    assertThat(client.cancels)
        .containsExactly(ValrOrderRequest(pair = "BTCZAR", customerOrderId = "mine"))
    // Without a pair, VALR cannot be asked about an order that is not open.
    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ByClientOrderId("closed")) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ByClientOrderId("none")) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(client.cancels).hasSize(1)
  }

  @Test
  fun `a cancel VALR answers with no such order is closed if the order closed meanwhile`() {
    client.orders += held("racing")
    client.orders += held("vanished")
    client.before = { call, request ->
      if (call == "cancelOrder") {
        val id = (request as ValrOrderRequest).orderId
        if (id == "racing")
            client.orders[0] = client.orders[0].copy(status = ValrStatusTypes.FILLED)
        else client.orders.removeAt(1)
        throw valrStatusError(404, """{"message":"Order not found"}""", ErrorCodes.ORDER_NOT_FOUND)
      }
    }

    val closed = errorOf { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::racing")) }
    val missing = errorOf {
      testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::vanished"))
    }

    assertThat(closed?.code).isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(closed?.nativeDescription).isEqualTo("Order not found")
    assertThat(missing?.code).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `a cancel that fails otherwise is passed on as it failed`() {
    client.orders += held("abc")
    val failure = valrError(ErrorCodes.RATE_LIMITED, "VALR rate limited the request")
    client.before = { call, _ -> if (call == "cancelOrder") throw failure }

    val thrown =
        runCatching {
              runBlocking { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::abc")) }
            }
            .exceptionOrNull()

    assertThat(thrown).isEqualTo(failure)
  }

  @Test
  fun `several orders are cancelled by ID, with a result for each as it was given`() {
    client.orders += held("order-1")
    client.orders += held("order-2", pair = "BTCZAR")
    client.orders += held("done", status = ValrStatusTypes.CANCELLED)
    client.before = { call, request ->
      if (call == "cancelOrder" && (request as ValrOrderRequest).pair == "BTCZAR")
          throw valrError(ErrorCodes.UPSTREAM_FAILURE, "Unexpected response from VALR")
    }
    val ids =
        listOf(
            "BTC-USDT-SPOT::order-1",
            "BTC-ZAR-SPOT::order-2",
            "invalid-order-format",
            "BTC-USDT-SPOT::done",
            "BTC-USDT-SPOT::none",
            "BTC-USDT-SPOT::order-1")

    val results = runBlocking { testObj.cancelSeveral(account, OrderIdentifiers.ByIds(ids)) }

    assertThat(results.map { it.identifier }).isEqualTo(ids)
    assertThat(results.map { it.code() })
        .containsExactly(
            null,
            ErrorCodes.UPSTREAM_FAILURE,
            ErrorCodes.ORDER_NOT_FOUND,
            ErrorCodes.ORDER_ALREADY_CLOSED,
            ErrorCodes.ORDER_NOT_FOUND,
            null)
    // An identifier that is given twice is cancelled once.
    assertThat(client.cancels.map { it.orderId }.sortedBy { it })
        .containsExactly("order-1", "order-2")
  }

  @Test
  fun `several orders are cancelled by the caller's IDs within a market`() {
    client.orders += held("order-1", customerOrderId = "client-1")
    client.orders += held("order-2", customerOrderId = "client-2")
    client.orders += held("done", status = ValrStatusTypes.FILLED, customerOrderId = "client-3")
    client.orders += held("zar", pair = "BTCZAR", customerOrderId = "client-5")
    client.before = { call, request ->
      if (call == "cancelOrder" && (request as ValrOrderRequest).customerOrderId == "client-2")
          throw valrError(ErrorCodes.UPSTREAM_TIMEOUT, "VALR did not answer in time")
    }
    val ids = listOf("client-1", "client-2", "client-3", "client-4", "client-5")

    val results = runBlocking {
      testObj.cancelSeveral(account, OrderIdentifiers.ByClientOrderIdsForInstrument(spot, ids))
    }

    assertThat(results.map { it.identifier }).isEqualTo(ids)
    assertThat(results.map { it.code() })
        .containsExactly(
            null,
            ErrorCodes.UPSTREAM_TIMEOUT,
            ErrorCodes.ORDER_ALREADY_CLOSED,
            ErrorCodes.ORDER_NOT_FOUND,
            // The order is open, but in a different market from the one named.
            ErrorCodes.ORDER_NOT_FOUND)
    assertThat(client.cancels.sortedBy { it.customerOrderId })
        .containsExactly(
            ValrOrderRequest(pair = "BTCUSDT", customerOrderId = "client-1"),
            ValrOrderRequest(pair = "BTCUSDT", customerOrderId = "client-2"))
    // The open orders are read once. Only an order that is not among them is read separately.
    assertThat(accountCalls().count { it == "openOrders" }).isEqualTo(1)
    assertThat(accountCalls().count { it == "orderStatusByCustomerOrderId" }).isEqualTo(3)
  }

  @Test
  fun `several orders are cancelled by the caller's IDs alone, each in the pair it is open in`() {
    client.orders += held("order-1", customerOrderId = "client-1")
    client.orders += held("order-2", pair = "BTCUSDTPERP", customerOrderId = "client-2")
    val ids = listOf("client-1", "client-2", "client-missing")

    val results = runBlocking {
      testObj.cancelSeveral(account, OrderIdentifiers.ByClientOrderIds(ids))
    }

    assertThat(results.map { it.identifier }).isEqualTo(ids)
    assertThat(results.map { it.code() }).containsExactly(null, null, ErrorCodes.ORDER_NOT_FOUND)
    assertThat(client.cancels.sortedBy { it.customerOrderId })
        .containsExactly(
            ValrOrderRequest(pair = "BTCUSDT", customerOrderId = "client-1"),
            ValrOrderRequest(pair = "BTCUSDTPERP", customerOrderId = "client-2"))
    assertThat(client.working()).isEmpty()
  }

  @Test
  fun `cancelling no orders asks VALR nothing`() {
    val results = runBlocking {
      testObj.cancelSeveral(account, OrderIdentifiers.ByIds(emptyList())) +
          testObj.cancelSeveral(account, OrderIdentifiers.ByClientOrderIds(emptyList())) +
          testObj.cancelSeveral(
              account, OrderIdentifiers.ByClientOrderIdsForInstrument(spot, emptyList()))
    }

    assertThat(results).isEmpty()
    assertThat(accountCalls()).isEmpty()
  }

  @Test
  fun `every order is cancelled with VALR's orders and its conditional orders apart`() {
    client.orders += held("order-1")
    client.orders += held("order-2", pair = "BTCZAR")

    runBlocking { testObj.cancelAll(account, OrdersScope.Global) }

    assertThat(accountCalls()).containsExactly("cancelAllOrders", "cancelAllConditionalOrders")
    assertThat(client.working()).isEmpty()
  }

  @Test
  fun `every order of one market is cancelled in its pair, and no other`() {
    client.orders += held("order-1")
    client.orders += held("order-2", pair = "BTCZAR")

    runBlocking { testObj.cancelAll(account, OrdersScope.ByInstrument(zar)) }

    assertThat(accountCalls())
        .containsExactly("cancelAllOrdersForPair", "cancelAllConditionalOrdersForPair")
    assertThat(client.working().map { it.id }).containsExactly("order-1")
    assertThat(
            codeOf {
              testObj.cancelAll(account, OrdersScope.ByInstrument(Instrument.PerpInv("BTC", "USD")))
            })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
  }

  @Test
  fun `cancel all attempts conditional cancellation after a failure and reports it`() {
    client.before = { call, _ ->
      if (call == "cancelAllOrders") throw valrError(ErrorCodes.UNAVAILABLE, "unavailable")
    }
    assertThat(codeOf { testObj.cancelAll(account, OrdersScope.Global) })
        .isEqualTo(ErrorCodes.CANCEL_ALL_FAILED)
    assertThat(accountCalls()).containsExactly("cancelAllOrders", "cancelAllConditionalOrders")

    client.before = { call, _ ->
      if (call == "cancelAllConditionalOrders")
          throw valrError(ErrorCodes.UNAVAILABLE, "conditional unavailable")
    }
    assertThat(codeOf { testObj.cancelAll(account, OrdersScope.Global) })
        .isEqualTo(ErrorCodes.CANCEL_ALL_FAILED)
  }

  @Test
  fun `an order's state is what VALR's status stands for, and one not known is working`() {
    assertThat(ValrStatusTypes.PLACED.toOrderState()).isEqualTo(OrderState.LIVE)
    assertThat(ValrStatusTypes.PARTIALLY_FILLED.toOrderState()).isEqualTo(OrderState.LIVE)
    assertThat(ValrStatusTypes.INSTANT_ORDER_BALANCE_RESERVED.toOrderState())
        .isEqualTo(OrderState.PENDING)
    assertThat(ValrStatusTypes.FILLED.toOrderState()).isEqualTo(OrderState.FILLED)
    assertThat(ValrStatusTypes.FAILED.toOrderState()).isEqualTo(OrderState.REJECTED)
    assertThat(ValrStatusTypes.CANCELLED.toOrderState()).isEqualTo(OrderState.CANCELLED)
    assertThat(ValrStatusTypes.EXPIRED.toOrderState()).isEqualTo(OrderState.CANCELLED)
    assertThat(ValrStatusTypes.PARTIALLY_FILLED_AND_CANCELLED_DUE_TO_SLIPPAGE.toOrderState())
        .isEqualTo(OrderState.CANCELLED)
    assertThat("Something New".toOrderState()).isEqualTo(OrderState.LIVE)
  }

  @Test
  fun `a market order reads back sized as VALR reports it was placed`() {
    assertThat(valrMarketSizing(bd("120"), bd("0.002"))).isEqualTo(MarketSizing.Notional(bd("120")))
    assertThat(valrMarketSizing(bd("0"), bd("0.1"))).isEqualTo(MarketSizing.Size(bd("0.1")))
    assertThat(valrMarketSizing(bd("0"), bd("0"))).isNull()
    assertThat(valrMarketSizing(bd("0"), bd("0.1"))).isNotNull()
  }
}
