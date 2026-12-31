package io.plurex.sdk.provider.bybit.host.orders

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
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
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.TimeBound
import io.plurex.sdk.execution.TradeRole
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.FakeBybitV5Client
import io.plurex.sdk.provider.bybit.bybitV5LimitOrderFixture
import io.plurex.sdk.provider.bybit.bybitV5MarketOrderFixture
import io.plurex.sdk.provider.bybit.bybitV5StopLimitOrderFixture
import io.plurex.sdk.provider.bybit.client.*
import io.plurex.sdk.provider.bybit.warmMarkets
import io.plurex.sdk.provider.bybit.withMarkets
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class BybitOrdersTest {
  private val account = Credential.ApiKey(BYBIT_ID, "key", "secret")
  private val spot = Instrument.Spot("BTC", "USDT")
  private val perp = Instrument.Perp("BTC", "USDT")
  private val inverse = Instrument.PerpInv("BTC", "USD")
  private val ethInverse = Instrument.PerpInv("ETH", "USD")
  private val now = Instant.parse("2026-10-28T00:00:00Z")
  private val clock =
      object : Clock {
        override fun now(): Instant = now
      }

  private val client =
      FakeBybitV5Client().apply {
        withMarkets()
        symbols =
            symbols +
                (BybitProductType.inverse to
                    symbols.getValue(BybitProductType.inverse) + ("ETHUSD" to ethInverse))
        now = { (this@BybitOrdersTest.now - 1.minutes).toEpochMilliseconds() }
      }
  private val testObj = BybitOrders(client, warmMarkets(client), clock)

  private fun bd(value: String) = BigDecimal(value)

  private fun errorOf(call: suspend () -> Any?): ExecutionError? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)?.error

  private fun codeOf(call: suspend () -> Any?): String? = errorOf(call)?.code

  private fun CancelResult.code(): String? = (this as? CancelResult.Failed)?.error?.code

  /** The calls made to Bybit's order endpoints. The calls that load the markets are left out. */
  private fun orderCalls() = client.calls.filterNot { it.contains("ymbolsToInstruments") }

  /** Stores an order at the fake Bybit. It is working unless [status] says otherwise. */
  private fun hold(
      category: BybitProductType,
      symbol: String,
      orderId: String,
      status: BybitV5OrderStatus = BybitV5OrderStatus.New,
      orderLinkId: String? = null,
      created: Instant = now - 1.hours,
  ): BybitV5Order =
      bybitV5LimitOrderFixture()
          .copy(
              category = category,
              symbol = symbol,
              orderId = orderId,
              orderStatus = status,
              orderLinkId = orderLinkId,
              createdTime = created.toEpochMilliseconds().toString())
          .also { client.orders += it }

  private fun limit(
      instrument: Instrument = perp,
      side: OrderSide = OrderSide.BUY,
      size: String = "1",
      timeInForce: LimitOrderTif = LimitOrderTif.GTC,
      postOnly: Boolean = false,
      reduceOnly: Boolean = false,
      positionEffect: PositionEffect? = null,
      clientOrderId: String? = null,
  ) =
      NewOrder(
          instrument = instrument,
          side = side,
          clientOrderId = clientOrderId,
          reduceOnly = reduceOnly,
          positionEffect = positionEffect,
          type = NewOrder.Limit(bd(size), bd("50000"), timeInForce, postOnly))

  private fun market(
      instrument: Instrument,
      sizing: MarketSizing,
      side: OrderSide = OrderSide.BUY,
      reduceOnly: Boolean = false,
      positionEffect: PositionEffect? = null,
  ) =
      NewOrder(
          instrument = instrument,
          side = side,
          reduceOnly = reduceOnly,
          positionEffect = positionEffect,
          type = NewOrder.Market(sizing, MarketOrderTif.IOC))

  private fun submit(order: NewOrder): Order = runBlocking { testObj.submit(account, order) }

  // Submitting

  @Test
  fun `a limit order is placed as it is stated, and answered pending with Bybit's ID in its market`() {
    val order =
        limit(side = OrderSide.SELL, reduceOnly = true, clientOrderId = "mine", size = "0.002")

    val actual = submit(order)

    val sent = client.placed.single()
    assertThat(sent.category).isEqualTo(BybitProductType.linear)
    assertThat(sent.symbol).isEqualTo("BTCUSDT")
    assertThat(sent.side).isEqualTo(BybitSideV5.Sell)
    assertThat(sent.orderType).isEqualTo(BybitV5OrderType.Limit)
    assertThat(sent.qty).isEqualTo(bd("0.002"))
    assertThat(sent.price).isEqualTo(bd("50000"))
    assertThat(sent.timeInForce).isEqualTo(BybitV5TimeInForce.GTC)
    assertThat(sent.reduce_only).isEqualTo(true)
    assertThat(sent.positionIdx).isEqualTo(0)
    assertThat(sent.orderLinkId).isEqualTo("mine")
    assertThat(sent.triggerPrice).isNull()

    assertThat(actual)
        .isEqualTo(
            Order(
                id = "BTC-USDT-PERP::1",
                createdAt = now,
                side = OrderSide.SELL,
                instrument = perp,
                state = OrderState.PENDING,
                sizeTraded = BigDecimal.ZERO,
                clientOrderId = "mine",
                origin = OrderOrigin.User,
                type = Order.Limit(bd("0.002"), bd("50000")),
            ))
    // Bybit's answer to the create request is final, so the order is not read back.
    assertThat(orderCalls()).containsExactly("placeOrder")
  }

  @Test
  fun `a limit order's time in force and post only are sent as stated, and never one for the other`() {
    submit(limit(timeInForce = LimitOrderTif.IOC))
    submit(limit(timeInForce = LimitOrderTif.FOK))
    submit(limit(postOnly = true))

    assertThat(client.placed.map { it.timeInForce })
        .containsExactly(
            BybitV5TimeInForce.IOC, BybitV5TimeInForce.FOK, BybitV5TimeInForce.PostOnly)

    // Bybit cannot take both options, so the order is refused before Bybit is called.
    val refused = errorOf {
      testObj.submit(account, limit(timeInForce = LimitOrderTif.IOC, postOnly = true))
    }
    assertThat(refused?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(refused?.issues?.map { it.path }).isEqualTo(listOf("order.limit.post_only"))
    assertThat(client.placed).hasSize(3)
  }

  @Test
  fun `a position effect names the side of the hedged position, and reduce only is sent as stated`() {
    val effects =
        listOf(
            Triple(OrderSide.BUY, PositionEffect.OPEN, 1),
            Triple(OrderSide.SELL, PositionEffect.CLOSE, 1),
            Triple(OrderSide.SELL, PositionEffect.OPEN, 2),
            Triple(OrderSide.BUY, PositionEffect.CLOSE, 2),
        )
    for ((side, effect, positionIdx) in effects) {
      submit(limit(side = side, positionEffect = effect))
      val sent = client.placed.last()
      assertThat(sent.side).isEqualTo(side.toBybitSide())
      assertThat(sent.positionIdx, name = "$side $effect").isEqualTo(positionIdx)
      assertThat(sent.reduce_only).isEqualTo(false)

      submit(market(perp, MarketSizing.Size(bd("1")), side = side, positionEffect = effect))
      assertThat(client.placed.last().positionIdx, name = "market $side $effect")
          .isEqualTo(positionIdx)
    }

    submit(limit(side = OrderSide.SELL, positionEffect = PositionEffect.CLOSE, reduceOnly = true))
    assertThat(client.placed.last().reduce_only).isEqualTo(true)
    assertThat(client.placed.last().positionIdx).isEqualTo(1)
  }

  @Test
  fun `a spot market order is sized in the base coin or the quote coin`() {
    val bySize = submit(market(spot, MarketSizing.Size(bd("1"))))
    val byNotional = submit(market(spot, MarketSizing.Notional(bd("1000"))))

    assertThat(client.placed.map { it.qty }).containsExactly(bd("1"), bd("1000"))
    assertThat(client.placed.map { it.marketUnit })
        .containsExactly(BybitV5MarketUnit.baseCoin, BybitV5MarketUnit.quoteCoin)
    assertThat(client.placed.map { it.orderType }.distinct())
        .containsExactly(BybitV5OrderType.Market)
    assertThat(client.placed.map { it.timeInForce }.distinct())
        .containsExactly(BybitV5TimeInForce.IOC)
    // Spot has no reduce only and no position index.
    assertThat(client.placed.map { it.reduce_only }.distinct()).containsExactly(null)
    assertThat(client.placed.map { it.positionIdx }.distinct()).containsExactly(null)

    assertThat(bySize.state).isEqualTo(OrderState.PENDING)
    assertThat(bySize.sizeTraded).isEqualTo(BigDecimal.ZERO)
    assertThat(bySize.averagePrice).isNull()
    assertThat(bySize.totalFees).isEmpty()
    assertThat(bySize.side).isEqualTo(OrderSide.BUY)
    assertThat(bySize.origin).isEqualTo(OrderOrigin.User)
    assertThat(bySize.type).isEqualTo(Order.Market(MarketSizing.Size(bd("1"))))
    assertThat(byNotional.type).isEqualTo(Order.Market(MarketSizing.Notional(bd("1000"))))
    assertThat(orderCalls()).containsExactly("placeOrder", "placeOrder")
  }

  @Test
  fun `a contract's market order is sized in contracts, with no unit`() {
    submit(market(perp, MarketSizing.Size(bd("1")), side = OrderSide.SELL, reduceOnly = true))

    val sent = client.placed.single()
    assertThat(sent.marketUnit).isNull()
    assertThat(sent.reduce_only).isEqualTo(true)
    assertThat(sent.positionIdx).isEqualTo(0)
  }

  @Test
  fun `a contract's trigger limit order states its direction and the price it watches`() {
    val trigger = Trigger(bd("50500"), TriggerCondition.REF_PRICE_GTE, TriggerReferencePrice.MARK)
    val order =
        NewOrder(
            instrument = perp,
            side = OrderSide.BUY,
            reduceOnly = true,
            type = NewOrder.TriggerLimit(bd("1"), bd("51000"), LimitOrderTif.GTC, false, trigger))

    val actual = submit(order)

    val sent = client.placed.single()
    assertThat(sent.category).isEqualTo(BybitProductType.linear)
    assertThat(sent.orderType).isEqualTo(BybitV5OrderType.Limit)
    assertThat(sent.triggerDirection).isEqualTo(1)
    assertThat(sent.triggerBy).isEqualTo(BybitV5TriggerBy.MarkPrice)
    assertThat(sent.triggerPrice).isEqualTo(bd("50500"))
    assertThat(sent.orderFilter).isNull()
    assertThat(sent.reduce_only).isEqualTo(true)
    assertThat(actual.type).isEqualTo(Order.TriggerLimit(bd("1"), bd("51000"), trigger))
  }

  @Test
  fun `a contract's trigger market order states its direction and the price it watches`() {
    val trigger = Trigger(bd("49500"), TriggerCondition.REF_PRICE_LTE, TriggerReferencePrice.INDEX)
    val sizing = MarketSizing.Size(bd("1"))
    val order =
        NewOrder(
            instrument = perp,
            side = OrderSide.SELL,
            reduceOnly = true,
            type = NewOrder.TriggerMarket(sizing, MarketOrderTif.IOC, trigger))

    val actual = submit(order)

    val sent = client.placed.single()
    assertThat(sent.orderType).isEqualTo(BybitV5OrderType.Market)
    assertThat(sent.triggerDirection).isEqualTo(2)
    assertThat(sent.triggerBy).isEqualTo(BybitV5TriggerBy.IndexPrice)
    assertThat(sent.triggerPrice).isEqualTo(bd("49500"))
    assertThat(sent.qty).isEqualTo(bd("1"))
    assertThat(actual.type).isEqualTo(Order.TriggerMarket(sizing, trigger))
  }

  @Test
  fun `a spot trigger is a stop order, which has no direction and no price to choose`() {
    val trigger =
        Trigger(bd("50500"), TriggerCondition.REF_PRICE_GTE, TriggerReferencePrice.LAST_TRADE)
    val limit =
        submit(
            NewOrder(
                instrument = spot,
                side = OrderSide.BUY,
                reduceOnly = false,
                type =
                    NewOrder.TriggerLimit(
                        bd("0.001"), bd("51000"), LimitOrderTif.GTC, false, trigger)))
    val market =
        submit(
            NewOrder(
                instrument = spot,
                side = OrderSide.BUY,
                reduceOnly = false,
                type =
                    NewOrder.TriggerMarket(
                        MarketSizing.Notional(bd("100")), MarketOrderTif.IOC, trigger)))

    // Bybit does not report which way a spot trigger fires, so the order read back has no
    // condition.
    val readBack = Trigger(bd("50500"), condition = null, TriggerReferencePrice.LAST_TRADE)
    assertThat((limit.type as Order.TriggerLimit).trigger).isEqualTo(readBack)
    assertThat((market.type as Order.TriggerMarket).trigger).isEqualTo(readBack)

    for (sent in client.placed) {
      assertThat(sent.orderFilter).isEqualTo(BybitV5OrderFilter.StopOrder)
      assertThat(sent.triggerPrice).isEqualTo(bd("50500"))
      assertThat(sent.triggerDirection).isNull()
      assertThat(sent.triggerBy).isNull()
    }
    assertThat(client.placed.last().marketUnit).isEqualTo(BybitV5MarketUnit.quoteCoin)
  }

  @Test
  fun `an order that breaks its market's rules is refused before Bybit is called`() {
    val offIncrement = errorOf { testObj.submit(account, limit(size = "0.0015")) }
    assertThat(offIncrement?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(offIncrement?.issues?.map { it.path }).isEqualTo(listOf("order.limit.size"))

    // Spot does not offer reduce only, and the inverse perpetual does not offer a position effect.
    val refused =
        listOf(
            limit(instrument = spot, size = "0.001", reduceOnly = true),
            limit(instrument = inverse, positionEffect = PositionEffect.OPEN),
            market(spot, MarketSizing.Notional(bd("1"))),
            market(perp, MarketSizing.Notional(bd("100"))),
        )
    for (order in refused) {
      assertThat(codeOf { testObj.submit(account, order) }, name = "$order")
          .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    }
    assertThat(
            codeOf { testObj.submit(account, limit(instrument = Instrument.Spot("SOL", "USDT"))) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(orderCalls()).isEmpty()
  }

  @Test
  fun `an order Bybit refuses fails as Bybit's client reported it`() {
    val thrown = bybitRetCodeError(110007, "ab not enough for new order")!!
    client.before = { call, _ -> if (call == "placeOrder") throw thrown }

    val caught = runCatching { submit(limit()) }.exceptionOrNull()

    assertThat(caught).isEqualTo(thrown)
    assertThat(thrown.error.code).isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
  }

  // Reading

  @Test
  fun `an order is found working, and then in the history, in the market its ID names`() {
    hold(BybitProductType.inverse, "ETHUSD", "closed", BybitV5OrderStatus.Cancelled)
    hold(BybitProductType.linear, "BTCUSDT", "open")

    val closed = runBlocking {
      testObj.get(account, OrderIdentifier.ById("closed".toOrderId(ethInverse)))
    }
    val open = runBlocking { testObj.get(account, OrderIdentifier.ById("BTC-USDT-PERP::open")) }

    assertThat(closed.instrument).isEqualTo(ethInverse)
    assertThat(closed.state).isEqualTo(OrderState.CANCELLED)
    assertThat(closed.id).isEqualTo("ETH-USD-PERPINV::closed")
    assertThat(open.instrument).isEqualTo(perp)
    assertThat(open.state).isEqualTo(OrderState.LIVE)
    assertThat(orderCalls()).containsExactly("getOrders", "getOrdersHistory", "getOrders")
  }

  @Test
  fun `an order Bybit does not hold, and an ID that is none of this host's, is not found`() {
    hold(BybitProductType.linear, "BTCUSDT", "1")
    val missing =
        listOf(
            "BTC-USDT-PERP::2",
            // The order is in a different market from the one in the ID.
            "BTC-USDT-SPOT::1",
            "1",
            "BTC-USDT-PERP::",
            "BTC-USDT-PERP",
            "BTCUSDT::1",
            "BTC-USDT-FUT_20261225::1",
            "",
        )

    for (id in missing) {
      assertThat(codeOf { testObj.get(account, OrderIdentifier.ById(id)) }, name = id)
          .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    }
    assertThat(codeOf { testObj.get(account, OrderIdentifier.ByClientOrderId("nobody's")) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(
            codeOf {
              testObj.get(account, OrderIdentifier.ByClientOrderIdForInstrument(perp, "nobody's"))
            })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `a queried order reports who placed it, in every order shape`() {
    val shapes =
        listOf(
            bybitV5LimitOrderFixture(),
            bybitV5MarketOrderFixture(),
            bybitV5StopLimitOrderFixture(),
            bybitV5MarketOrderFixture().copy(triggerPrice = bd("10"), triggerDirection = 1),
        )
    shapes.forEachIndexed { i, shape ->
      client.orders +=
          shape.copy(
              category = BybitProductType.linear,
              orderId = "liq-$i",
              symbol = "BTCUSDT",
              orderStatus = BybitV5OrderStatus.New,
              createType = "CreateByTakeOver_PassThrough")

      val actual = runBlocking {
        testObj.get(account, OrderIdentifier.ById("liq-$i".toOrderId(perp)))
      }

      assertThat(actual.origin).isEqualTo(OrderOrigin.Liquidation)
    }
  }

  @Test
  fun `an order is found by the caller's ID, across the derivatives Bybit answers together`() {
    hold(BybitProductType.inverse, "BTCUSD", "i-1", orderLinkId = "inverse-order")
    hold(BybitProductType.spot, "BTCUSDT", "s-1", BybitV5OrderStatus.Filled, "spot-order")
    hold(BybitProductType.linear, "BTCUSDT", "p-1", orderLinkId = "shared")
    hold(BybitProductType.inverse, "BTCUSD", "i-2", orderLinkId = "shared")

    fun byClientId(id: String) = runBlocking {
      testObj.get(account, OrderIdentifier.ByClientOrderId(id))
    }
    fun inMarket(instrument: Instrument, id: String) = runBlocking {
      testObj.get(account, OrderIdentifier.ByClientOrderIdForInstrument(instrument, id))
    }

    assertThat(byClientId("inverse-order").id).isEqualTo("BTC-USD-PERPINV::i-1")
    assertThat(byClientId("inverse-order").clientOrderId).isEqualTo("inverse-order")
    assertThat(byClientId("spot-order").id).isEqualTo("BTC-USDT-SPOT::s-1")
    assertThat(byClientId("spot-order").state).isEqualTo(OrderState.FILLED)
    // Bybit can answer a lookup in one market with an order of another market. That order is not
    // used.
    assertThat(inMarket(inverse, "shared").id).isEqualTo("BTC-USD-PERPINV::i-2")
    assertThat(inMarket(perp, "shared").id).isEqualTo("BTC-USDT-PERP::p-1")
    assertThat(codeOf { inMarket(spot, "shared") }).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `several orders are read each in turn, and one that is not known is left out`() {
    hold(BybitProductType.linear, "BTCUSDT", "p-1", orderLinkId = "mine")
    hold(BybitProductType.spot, "BTCUSDT", "s-1", BybitV5OrderStatus.Cancelled)

    val byIds = runBlocking {
      testObj.getSeveral(
          account,
          OrderIdentifiers.ByIds(
              listOf(
                  "BTC-USDT-SPOT::s-1", "BTC-USDT-PERP::gone", "not an ID", "BTC-USDT-PERP::p-1")))
    }
    val byClientIds = runBlocking {
      testObj.getSeveral(account, OrderIdentifiers.ByClientOrderIds(listOf("nobody's", "mine")))
    }
    val inMarket = runBlocking {
      testObj.getSeveral(
          account, OrderIdentifiers.ByClientOrderIdsForInstrument(perp, listOf("mine", "nobody's")))
    }

    assertThat(byIds.map { it.id }).containsExactly("BTC-USDT-SPOT::s-1", "BTC-USDT-PERP::p-1")
    assertThat(byClientIds.map { it.id }).containsExactly("BTC-USDT-PERP::p-1")
    assertThat(inMarket.map { it.id }).containsExactly("BTC-USDT-PERP::p-1")
  }

  // Listing

  @Test
  fun `the open orders of every market are one page, newest first, read to the end of each of Bybit's`() {
    client.openOrderPageSize = 1
    hold(BybitProductType.spot, "BTCUSDT", "s-1", created = now - 4.hours)
    hold(BybitProductType.linear, "BTCUSDT", "p-1", created = now - 1.hours)
    hold(BybitProductType.linear, "BTCUSDT", "p-2", created = now - 3.hours)
    hold(BybitProductType.linear, "BTCPERP", "c-1", created = now - 2.hours)
    hold(BybitProductType.inverse, "BTCUSD", "i-1", created = now - 5.hours)
    hold(BybitProductType.inverse, "BTCUSD", "done", BybitV5OrderStatus.Filled)

    val page = runBlocking { testObj.listOpen(account, OrdersScope.Global, null) }

    assertThat(page.nextCursor).isNull()
    assertThat(page.items.map { it.id })
        .containsExactly(
            "BTC-USDT-PERP::p-1",
            "BTC-USDC-PERP::c-1",
            "BTC-USDT-PERP::p-2",
            "BTC-USDT-SPOT::s-1",
            "BTC-USD-PERPINV::i-1",
        )
    // This listing never issues a cursor, so any cursor is refused.
    assertThat(codeOf { testObj.listOpen(account, OrdersScope.Global, "1") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `an order Bybit still lists among the working ones once it has closed is not an open order`() {
    hold(BybitProductType.linear, "BTCUSDT", "open")
    hold(BybitProductType.linear, "BTCUSDT", "filled", BybitV5OrderStatus.Filled)
    hold(BybitProductType.spot, "BTCUSDT", "cancelled", BybitV5OrderStatus.Cancelled)
    client.listedOnceClosed += listOf("filled", "cancelled")

    val everywhere = runBlocking { testObj.listOpen(account, OrdersScope.Global, null) }
    val inPerp = runBlocking { testObj.listOpen(account, OrdersScope.ByInstrument(perp), null) }
    val inSpot = runBlocking { testObj.listOpen(account, OrdersScope.ByInstrument(spot), null) }

    assertThat(everywhere.items.map { it.id }).containsExactly("BTC-USDT-PERP::open")
    assertThat(inPerp.items.map { it.id }).containsExactly("BTC-USDT-PERP::open")
    // A page that holds only closed orders is empty, but it is not the end of Bybit's listing.
    assertThat(inSpot.items).isEmpty()
    assertThat(inSpot.nextCursor).isNotNull()
  }

  @Test
  fun `the open orders of one market are paged by Bybit's cursor, to a page with none`() {
    client.openOrderPageSize = 2
    hold(BybitProductType.linear, "BTCUSDT", "p-1", created = now - 1.hours)
    hold(BybitProductType.linear, "BTCUSDT", "p-2", created = now - 2.hours)
    hold(BybitProductType.linear, "BTCUSDT", "p-3", created = now - 3.hours)
    hold(BybitProductType.linear, "BTCPERP", "c-1")
    hold(BybitProductType.spot, "BTCUSDT", "s-1")
    val scope = OrdersScope.ByInstrument(perp)

    val first = runBlocking { testObj.listOpen(account, scope, null) }
    val second = runBlocking { testObj.listOpen(account, scope, first.nextCursor) }
    val last = runBlocking { testObj.listOpen(account, scope, second.nextCursor) }

    assertThat(first.items.map { it.id })
        .containsExactly("BTC-USDT-PERP::p-1", "BTC-USDT-PERP::p-2")
    assertThat(second.items.map { it.id }).containsExactly("BTC-USDT-PERP::p-3")
    // Bybit ends a listing with a blank cursor, which counts as no cursor.
    assertThat(last).isEqualTo(Page(emptyList()))
    // The returned cursor is the host's own and not Bybit's, which was "2".
    assertThat(first.nextCursor).isNotEqualTo("2")
  }

  @Test
  fun `a cursor the listing of one market's open orders did not give is refused before Bybit is called`() {
    client.openOrderPageSize = 1
    hold(BybitProductType.linear, "BTCUSDT", "p-1")
    hold(BybitProductType.linear, "BTCUSDT", "p-2")
    hold(BybitProductType.spot, "BTCUSDT", "s-1")
    hold(BybitProductType.spot, "BTCUSDT", "s-2")
    hold(BybitProductType.linear, "BTCUSDT", "filled", BybitV5OrderStatus.Filled)
    val (ofPerp, ofSpot, ofFills) =
        runBlocking {
          listOf(
              testObj.listOpen(account, OrdersScope.ByInstrument(perp), null).nextCursor!!,
              testObj.listOpen(account, OrdersScope.ByInstrument(spot), null).nextCursor!!,
              testObj.listFills(account, FillsQuery.ByInstrument(perp), null).nextCursor!!)
        }
    client.calls.clear()

    // Bybit's own cursor, an invalid text, and the cursors of another market and of another
    // listing.
    for (cursor in listOf("1", "not a cursor", ofSpot, ofFills)) {
      assertThat(codeOf { testObj.listOpen(account, OrdersScope.ByInstrument(perp), cursor) })
          .isEqualTo(ErrorCodes.INVALID_REQUEST)
    }
    assertThat(client.calls).isEmpty()
    assertThat(
            runBlocking { testObj.listOpen(account, OrdersScope.ByInstrument(perp), ofPerp) }
                .items
                .map { it.id })
        .containsExactly("BTC-USDT-PERP::p-2")
  }

  private suspend fun <T> walk(page: suspend (String?) -> Page<T>): List<T> {
    val items = mutableListOf<T>()
    var cursor: String? = null
    var pages = 0
    do {
      val result = page(cursor)
      items.addAll(result.items)
      cursor = result.nextCursor
      check(++pages < 500) { "cursor walk did not end" }
    } while (cursor != null)
    return items
  }

  @Test
  fun `closed order walks visit every order once across 7 day windows and categories`() {
    val history =
        listOf(BybitProductType.spot, BybitProductType.linear, BybitProductType.inverse)
            .associateWith { category ->
              (0 until 80).map { i ->
                hold(
                    category = category,
                    symbol = if (category == BybitProductType.inverse) "BTCUSD" else "BTCUSDT",
                    orderId = "$category-$i",
                    status = BybitV5OrderStatus.Filled,
                    created = now - (i / 3 * 18).hours - category.ordinal.minutes)
              }
            }
    val after = now - 15.days
    val before = now - 10.days
    fun createdIn(range: ClosedRange<Instant>) =
        history.values.flatten().filter {
          Instant.fromEpochMilliseconds(it.createdTime.toLong()) in range
        }

    val afterWalk = runBlocking {
      walk {
        testObj.listClosed(
            account, ClosedOrdersQuery(OrdersScope.Global, TimeBound.After(after)), it)
      }
    }
    val beforeWalk = runBlocking {
      walk {
        testObj.listClosed(
            account, ClosedOrdersQuery(OrdersScope.Global, TimeBound.Before(before)), it)
      }
    }
    val plainWalk = runBlocking {
      walk { testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.Global), it) }
    }
    val marketWalk = runBlocking {
      walk { testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.ByInstrument(inverse)), it) }
    }

    assertThat(afterWalk.map { parseOrderId(it.id)!!.nativeId })
        .containsExactlyInAnyOrder(*createdIn(after..now).map { it.orderId }.toTypedArray())
    assertThat(afterWalk.map { it.createdAt })
        .isEqualTo(afterWalk.map { it.createdAt }.sortedDescending())
    assertThat(beforeWalk.map { parseOrderId(it.id)!!.nativeId })
        .containsExactlyInAnyOrder(
            *createdIn(Instant.DISTANT_PAST..before).map { it.orderId }.toTypedArray())
    assertThat(plainWalk).hasSize(history.values.sumOf { it.size })
    assertThat(plainWalk.map { it.id }.distinct()).hasSize(plainWalk.size)
    assertThat(marketWalk.map { parseOrderId(it.id)!!.nativeId })
        .containsExactlyInAnyOrder(
            *history.getValue(BybitProductType.inverse).map { it.orderId }.toTypedArray())
    assertThat(marketWalk.map { it.instrument }.distinct()).containsExactly(inverse)
    // Bybit refuses a window of more than 7 days.
    assertThat(
            client.historyWindows.filter { (_, start, end) ->
              end!! - start!! > 7.days.inWholeMilliseconds
            })
        .isEmpty()
  }

  @Test
  fun `an order cancelled with nothing traded is among the closed orders, and pages with the traded`() {
    val traded =
        (0 until 70).map {
          hold(
              BybitProductType.linear,
              "BTCUSDT",
              "traded-$it",
              BybitV5OrderStatus.Filled,
              created = now - (it * 2 + 1).minutes)
        }
    val untraded =
        (0 until 70).map {
          hold(
              BybitProductType.linear,
              "BTCUSDT",
              "untraded-$it",
              if (it % 2 == 0) BybitV5OrderStatus.Cancelled else BybitV5OrderStatus.Rejected,
              created = now - (it * 2 + 2).minutes)
        }

    for (scope in listOf(OrdersScope.Global, OrdersScope.ByInstrument(perp))) {
      val listed = runBlocking {
        walk { testObj.listClosed(account, ClosedOrdersQuery(scope), it) }
      }

      assertThat(listed.map { it.id }, name = "$scope")
          .containsExactlyInAnyOrder(
              *(traded + untraded).map { "BTC-USDT-PERP::${it.orderId}" }.toTypedArray())
      assertThat(listed.map { it.createdAt })
          .isEqualTo(listed.map { it.createdAt }.sortedDescending())
    }
  }

  @Test
  fun `derivatives history mixing inverse orders into the linear query resolves them as inverse`() {
    val mixedIn = hold(BybitProductType.linear, "BTCUSD", "inv-1", BybitV5OrderStatus.Cancelled)
    client.orders += mixedIn.copy(category = BybitProductType.inverse)

    val page = runBlocking {
      testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.Global), null)
    }

    assertThat(page.items.map { it.instrument }).containsExactly(inverse)
  }

  @Test
  fun `the closed orders leave out what is still working, and what is in a market Bybit describes nowhere`() {
    hold(BybitProductType.linear, "BTCUSDT", "working", BybitV5OrderStatus.New)
    hold(BybitProductType.linear, "BTCUSDT", "filled", BybitV5OrderStatus.Filled)
    hold(BybitProductType.linear, "GONEUSDT", "nowhere", BybitV5OrderStatus.Filled)
    hold(BybitProductType.linear, "OLDUSDT", "delisted", BybitV5OrderStatus.Rejected)
    val old = Instrument.Perp("OLD", "USDT")
    client.delisted = mapOf((BybitProductType.linear to "OLDUSDT") to old)

    val page = runBlocking {
      testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.Global), null)
    }

    assertThat(page.items.map { it.id })
        .containsExactlyInAnyOrder("BTC-USDT-PERP::filled", "OLD-USDT-PERP::delisted")
  }

  @Test
  fun `a bound that leaves no time to list is an empty listing, and a cursor that is none is refused`() {
    val query = ClosedOrdersQuery(OrdersScope.Global, TimeBound.After(now + 1.hours))

    assertThat(runBlocking { testObj.listClosed(account, query, null) })
        .isEqualTo(Page(emptyList()))
    assertThat(orderCalls()).isEmpty()
    for (cursor in listOf("not a cursor", "e30", "!")) {
      assertThat(
              codeOf { testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.Global), cursor) },
              name = cursor)
          .isEqualTo(ErrorCodes.INVALID_REQUEST)
      assertThat(codeOf { testObj.listFills(account, FillsQuery.Global, cursor) }, name = cursor)
          .isEqualTo(ErrorCodes.INVALID_REQUEST)
    }
  }

  // Fills

  private fun execution(
      execId: String = "fill-1",
      execTime: String = (now - 1.hours).toEpochMilliseconds().toString(),
      feeCurrency: String = "",
      isMaker: Boolean = false,
      symbol: String = "BTCUSDT",
  ) =
      BybitV5Execution(
          symbol = symbol,
          orderId = "order-1",
          side = BybitSideV5.Buy,
          execId = execId,
          execPrice = bd("50000"),
          execQty = bd("0.25"),
          execFee = bd("0.001"),
          execTime = execTime,
          execType = "Trade",
          feeCurrency = feeCurrency,
          isMaker = isMaker)

  @Test
  fun `the fills of one order are asked for by its ID and paged by Bybit's cursor`() {
    client.executions =
        mapOf(
            BybitProductType.linear to
                listOf(
                    execution("fill-2", execTime = "2000"),
                    execution("fill-1", execTime = "1000", isMaker = true),
                    execution("another-order's").copy(orderId = "order-2")),
            BybitProductType.spot to listOf(execution("another-market's")))
    val query = FillsQuery.ByOrderId("order-1".toOrderId(perp))

    val first = runBlocking { testObj.listFills(account, query, cursor = null) }
    val last = runBlocking { testObj.listFills(account, query, first.nextCursor) }

    assertThat(first.items.map { it.id }).containsExactly("fill-2", "fill-1")
    // Bybit sends a cursor with a page that has a fill, and none with the page after the last one.
    assertThat(last).isEqualTo(Page(emptyList()))
    val fill = first.items.last()
    assertThat(fill.id).isEqualTo("fill-1")
    assertThat(fill.orderId).isEqualTo("BTC-USDT-PERP::order-1")
    assertThat(fill.instrument).isEqualTo(perp)
    assertThat(fill.side).isEqualTo(OrderSide.BUY)
    assertThat(fill.executedAt).isEqualTo(Instant.fromEpochMilliseconds(1000))
    assertThat(fill.price).isEqualTo(bd("50000"))
    assertThat(fill.size).isEqualTo(bd("0.25"))
    assertThat(fill.role).isEqualTo(TradeRole.MAKER)
    // A fee without a currency is in the settlement asset of a linear contract.
    assertThat(fill.fees.single().asset).isEqualTo("USDT")
    assertThat(fill.fees.single().value).isEqualTo(bd("0.001"))
    assertThat(fill.realizedPnl).isNull()
    // The request has no time range, so an order's fills are found however old they are.
    assertThat(client.historyWindows).isEmpty()
    assertThat(codeOf { testObj.listFills(account, FillsQuery.ByOrderId("order-1"), null) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `a cursor the listing of one order's fills did not give is refused before Bybit is called`() {
    client.executions =
        mapOf(
            BybitProductType.linear to
                listOf(execution("fill-1"), execution("other's").copy(orderId = "order-2")))
    val query = FillsQuery.ByOrderId("order-1".toOrderId(perp))
    val other = FillsQuery.ByOrderId("order-2".toOrderId(perp))
    val (own, ofOther, ofMarket) =
        runBlocking {
          listOf(
              testObj.listFills(account, query, null).nextCursor!!,
              testObj.listFills(account, other, null).nextCursor!!,
              testObj.listFills(account, FillsQuery.ByInstrument(perp), null).nextCursor!!)
        }
    client.calls.clear()

    // Bybit's own cursor, an invalid text, and the cursors of another order and of another listing.
    for (cursor in listOf("1", "not a cursor", ofOther, ofMarket)) {
      assertThat(codeOf { testObj.listFills(account, query, cursor) })
          .isEqualTo(ErrorCodes.INVALID_REQUEST)
    }
    assertThat(client.calls).isEmpty()
    assertThat(runBlocking { testObj.listFills(account, query, own) }).isEqualTo(Page(emptyList()))
  }

  @Test
  fun `a fill both derivatives categories answer with is listed once among the fills of the account`() {
    val inInverse = execution("inverse-fill", symbol = "BTCUSD")
    client.executions =
        mapOf(
            BybitProductType.linear to listOf(execution("linear-fill"), inInverse),
            BybitProductType.inverse to listOf(inInverse))

    val fills = runBlocking { walk { testObj.listFills(account, FillsQuery.Global, it) } }

    assertThat(fills.map { it.id to it.instrument })
        .containsExactlyInAnyOrder("linear-fill" to perp, "inverse-fill" to inverse)
  }

  @Test
  fun `the fills of one market are asked for by its symbol, with the fee in the currency Bybit names`() {
    client.executions =
        mapOf(
            BybitProductType.spot to
                listOf(
                    execution(feeCurrency = "BTC"),
                    execution("free").copy(execFee = BigDecimal.ZERO),
                    execution("another-market's", symbol = "ETHUSDT")),
            BybitProductType.linear to listOf(execution("another-category's")))

    val fills = runBlocking {
      walk { testObj.listFills(account, FillsQuery.ByInstrument(spot), it) }
    }

    assertThat(fills.map { it.id }).containsExactlyInAnyOrder("fill-1", "free")
    val fill = fills.first { it.id == "fill-1" }
    assertThat(fill.fees.single().asset).isEqualTo("BTC")
    assertThat(fill.role).isEqualTo(TradeRole.TAKER)
    assertThat(fill.instrument).isEqualTo(spot)
    assertThat(fills.first { it.id == "free" }.fees).isEmpty()
  }

  @Test
  fun `fill walks reach every retained fill once, newest first, across windows and categories`() {
    fun fill(id: String, age: Duration, symbol: String = "BTCUSDT") =
        execution(id, execTime = (now - age).toEpochMilliseconds().toString(), symbol = symbol)
    val history =
        mapOf(
            BybitProductType.spot to
                listOf(
                    fill("spot-recent", 1.hours),
                    fill("spot-window-end", 7.days),
                    fill("spot-next-window", 7.days + 1.milliseconds),
                    fill("spot-quiet-gap", 300.days),
                    fill("spot-too-old", 729.days)),
            BybitProductType.linear to
                List(250) { fill("linear-$it", 3.days + it.minutes) } +
                    List(150) { fill("sweep-$it", 2.days) },
            BybitProductType.inverse to listOf(fill("inverse-old", 727.days, "BTCUSD")))
    client.executions = history

    val fills = runBlocking { walk { testObj.listFills(account, FillsQuery.Global, it) } }

    assertThat(fills.map { it.executedAt })
        .isEqualTo(fills.map { it.executedAt }.sortedDescending())
    assertThat(fills.mapNotNull { it.id })
        .containsExactlyInAnyOrder(
            *(history.values.flatten().map { it.execId } - "spot-too-old").toTypedArray())
    assertThat(fills.first { it.id == "inverse-old" }.instrument).isEqualTo(inverse)
    // A fee without a currency is in the base asset of an inverse contract.
    assertThat(fills.first { it.id == "inverse-old" }.fees.single().asset).isEqualTo("BTC")
    assertThat(
            client.historyWindows.filter { (_, start, end) ->
              end!! - start!! > 7.days.inWholeMilliseconds
            })
        .isEmpty()
  }

  @Test
  fun `fills in delisted markets carry the instrument Bybit describes, or the one a spot symbol spells`() {
    val delisted = Instrument.Perp("OLD", "USDT")
    client.delisted = mapOf((BybitProductType.linear to "OLDUSDT") to delisted)
    client.executions =
        mapOf(
            BybitProductType.linear to
                listOf(execution("listed"), execution("delisted", symbol = "OLDUSDT")),
            BybitProductType.spot to
                listOf(
                    execution("spot-delisted", symbol = "OLDUSDT"),
                    execution("spot-undescribed", symbol = "OLDEUR")))

    val fills = runBlocking { walk { testObj.listFills(account, FillsQuery.Global, it) } }

    assertThat(fills.associate { it.id to it.instrument })
        .isEqualTo(
            mapOf(
                "listed" to perp,
                "delisted" to delisted,
                "spot-delisted" to Instrument.Spot("OLD", "USDT")))
  }

  @Test
  fun `a delisted spot symbol that two listed quote coins could end spells no instrument`() {
    val listed = listOf(Instrument.Spot("ETH", "BTC"), Instrument.Spot("ETH", "WBTC"))

    assertThat(delistedSpotInstrument("OLDWBTC", listed)).isNull()
    assertThat(delistedSpotInstrument("OLDBTC", listed)).isEqualTo(Instrument.Spot("OLD", "BTC"))
    assertThat(delistedSpotInstrument("BTC", listed)).isNull()
  }

  // Cancelling

  @Test
  fun `an order is cancelled by its ID, in the market the ID names`() {
    hold(BybitProductType.inverse, "ETHUSD", "i-1")

    runBlocking { testObj.cancel(account, OrderIdentifier.ById("ETH-USD-PERPINV::i-1")) }

    assertThat(client.cancels)
        .containsExactly(BybitV5CancelOrder(BybitProductType.inverse, "ETHUSD", orderId = "i-1"))
    assertThat(client.working()).isEmpty()
    assertThat(orderCalls()).containsExactly("cancelOrder")
  }

  @Test
  fun `cancelling an order Bybit has closed says so, and one it never held is not found`() {
    hold(BybitProductType.linear, "BTCUSDT", "filled", BybitV5OrderStatus.Filled)
    hold(BybitProductType.spot, "BTCUSDT", "cancelled", BybitV5OrderStatus.Cancelled, "mine")

    // Bybit gives the same answer for a closed order and an unknown one: order not found.
    val closed = errorOf { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-PERP::filled")) }
    assertThat(closed?.code).isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(closed?.nativeCode).isEqualTo("110001")
    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::cancelled")) })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(
            codeOf {
              testObj.cancel(account, OrderIdentifier.ByClientOrderIdForInstrument(spot, "mine"))
            })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ByClientOrderId("mine")) })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)

    val missing = errorOf { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::never")) }
    assertThat(missing?.code).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(missing?.nativeCode).isEqualTo("170213")
    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ById("never")) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(
            codeOf {
              testObj.cancel(
                  account, OrderIdentifier.ByClientOrderIdForInstrument(perp, "nobody's"))
            })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(client.cancels).hasSize(5)
  }

  @Test
  fun `a cancel of an order Bybit did not find fails as the lookup failed, when it could not be looked up`() {
    hold(BybitProductType.linear, "BTCUSDT", "filled", BybitV5OrderStatus.Filled)
    client.before = { call, _ ->
      if (call == "getOrders") throw bybitRetCodeError(10006, "Too many visits!")!!
    }
    val id = "BTC-USDT-PERP::filled"

    // It is not known whether the order is closed or never existed, so neither is reported.
    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ById(id)) })
        .isEqualTo(ErrorCodes.RATE_LIMITED)
    val results = runBlocking { testObj.cancelSeveral(account, OrderIdentifiers.ByIds(listOf(id))) }
    assertThat(results.single().identifier).isEqualTo(id)
    assertThat(results.single().code()).isEqualTo(ErrorCodes.RATE_LIMITED)
  }

  @Test
  fun `a spot order that waits on its trigger is cancelled as a stop order, which Bybit finds it among`() {
    fun stop(orderId: String, orderLinkId: String) =
        bybitV5StopLimitOrderFixture()
            .copy(
                category = BybitProductType.spot,
                symbol = "BTCUSDT",
                orderId = orderId,
                orderLinkId = orderLinkId,
                orderStatus = BybitV5OrderStatus.Untriggered)
            .also { client.orders += it }
    stop("stop-1", "mine-1")
    stop("stop-2", "mine-2")
    stop("stop-3", "mine-3")

    runBlocking {
      testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::stop-1"))
      testObj.cancel(account, OrderIdentifier.ByClientOrderIdForInstrument(spot, "mine-2"))
      assertThat(
              testObj.cancelSeveral(
                  account, OrderIdentifiers.ByIds(listOf("BTC-USDT-SPOT::stop-3"))))
          .containsExactly(CancelResult.Accepted("BTC-USDT-SPOT::stop-3"))
    }

    assertThat(client.working()).isEmpty()
    // The first cancel looks among the working orders, where Bybit does not find the order. The
    // second looks for its ID among the stop orders.
    assertThat(client.cancels)
        .containsExactly(
            BybitV5CancelOrder(BybitProductType.spot, "BTCUSDT", orderId = "stop-1"),
            BybitV5CancelOrder(
                BybitProductType.spot,
                "BTCUSDT",
                orderId = "stop-1",
                orderFilter = BybitV5OrderFilter.StopOrder),
            BybitV5CancelOrder(BybitProductType.spot, "BTCUSDT", orderLinkId = "mine-2"),
            BybitV5CancelOrder(
                BybitProductType.spot,
                "BTCUSDT",
                orderId = "stop-2",
                orderFilter = BybitV5OrderFilter.StopOrder),
            BybitV5CancelOrder(
                BybitProductType.spot,
                "BTCUSDT",
                orderId = "stop-3",
                orderFilter = BybitV5OrderFilter.StopOrder))
    // Once cancelled, it is a closed order like any other.
    assertThat(codeOf { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-SPOT::stop-1")) })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
  }

  @Test
  fun `a cancel Bybit refuses for another reason fails as Bybit's client reported it`() {
    val thrown = bybitRetCodeError(10006, "Too many visits!")!!
    client.before = { call, _ -> if (call == "cancelOrder") throw thrown }

    val caught =
        runCatching {
              runBlocking { testObj.cancel(account, OrderIdentifier.ById("BTC-USDT-PERP::1")) }
            }
            .exceptionOrNull()

    assertThat(caught).isEqualTo(thrown)
    assertThat(orderCalls()).containsExactly("cancelOrder")
  }

  @Test
  fun `an order is cancelled by the caller's ID, in its market or wherever it is found`() {
    hold(BybitProductType.linear, "BTCUSDT", "p-1", orderLinkId = "in-market")
    hold(BybitProductType.inverse, "BTCUSD", "i-1", orderLinkId = "anywhere")

    runBlocking {
      testObj.cancel(account, OrderIdentifier.ByClientOrderIdForInstrument(perp, "in-market"))
      testObj.cancel(account, OrderIdentifier.ByClientOrderId("anywhere"))
    }

    assertThat(client.cancels)
        .containsExactly(
            BybitV5CancelOrder(BybitProductType.linear, "BTCUSDT", orderLinkId = "in-market"))
    assertThat(client.batchCancels)
        .containsExactly(
            BybitV5BatchCancelOrderRequest(
                BybitProductType.inverse,
                listOf(BybitV5BatchCancelOrderItem("BTCUSD", orderLinkId = "anywhere"))))
    assertThat(client.working()).isEmpty()
  }

  @Test
  fun `several orders are cancelled by ID in one batch for each category, with a result for each as given`() {
    hold(BybitProductType.spot, "BTCUSDT", "spot-1")
    hold(BybitProductType.linear, "BTCUSDT", "closed", BybitV5OrderStatus.Cancelled)
    val ids =
        listOf(
            "BTC-USDT-PERP::perp-1", "not an ID", "BTC-USDT-SPOT::spot-1", "BTC-USDT-PERP::closed")

    val results = runBlocking { testObj.cancelSeveral(account, OrderIdentifiers.ByIds(ids)) }

    assertThat(results.map { it.identifier }).isEqualTo(ids)
    assertThat(results.map { it.code() })
        .containsExactly(
            ErrorCodes.ORDER_NOT_FOUND,
            ErrorCodes.ORDER_NOT_FOUND,
            null,
            ErrorCodes.ORDER_ALREADY_CLOSED,
        )
    assertThat(results[2]).isEqualTo(CancelResult.Accepted("BTC-USDT-SPOT::spot-1"))
    assertThat(client.batchCancels)
        .containsExactlyInAnyOrder(
            BybitV5BatchCancelOrderRequest(
                BybitProductType.spot,
                listOf(BybitV5BatchCancelOrderItem("BTCUSDT", orderId = "spot-1"))),
            BybitV5BatchCancelOrderRequest(
                BybitProductType.linear,
                listOf(
                    BybitV5BatchCancelOrderItem("BTCUSDT", orderId = "perp-1"),
                    BybitV5BatchCancelOrderItem("BTCUSDT", orderId = "closed"))))
  }

  @Test
  fun `a batch takes ten cancels, and one that fails whole fails each of its orders alike`() {
    val ids = (1..23).map { "BTC-USDT-PERP::$it" }
    ids.take(22).forEach { hold(BybitProductType.linear, "BTCUSDT", parseOrderId(it)!!.nativeId) }
    client.before = { call, request ->
      val batch = request as? BybitV5BatchCancelOrderRequest
      if (call == "cancelBatchOrders" && batch!!.request.any { it.orderId == "11" })
          throw bybitRetCodeError(10006, "Too many visits!")!!
    }

    val results = runBlocking { testObj.cancelSeveral(account, OrderIdentifiers.ByIds(ids)) }

    assertThat(client.batchCancels.map { it.request.size }.sorted()).containsExactly(3, 10, 10)
    assertThat(results.map { it.identifier }).isEqualTo(ids)
    assertThat(results.map { it.code() })
        .isEqualTo(
            List(10) { null } +
                List(10) { ErrorCodes.RATE_LIMITED } +
                listOf(null, null, ErrorCodes.ORDER_NOT_FOUND))
  }

  @Test
  fun `several orders are cancelled by the caller's IDs in one market with Bybit's batch cancel`() {
    hold(BybitProductType.linear, "BTCUSDT", "p-1", orderLinkId = "cid-1")
    hold(BybitProductType.linear, "BTCUSDT", "p-2", orderLinkId = "cid-2")

    val results = runBlocking {
      testObj.cancelSeveral(
          account,
          OrderIdentifiers.ByClientOrderIdsForInstrument(perp, listOf("cid-1", "cid-2", "cid-3")))
    }

    assertThat(results)
        .isEqualTo(
            listOf(
                CancelResult.Accepted("cid-1"),
                CancelResult.Accepted("cid-2"),
                results[2],
            ))
    assertThat(results[2].identifier).isEqualTo("cid-3")
    assertThat(results[2].code()).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(client.batchCancels)
        .containsExactly(
            BybitV5BatchCancelOrderRequest(
                BybitProductType.linear,
                listOf(
                    BybitV5BatchCancelOrderItem("BTCUSDT", orderLinkId = "cid-1"),
                    BybitV5BatchCancelOrderItem("BTCUSDT", orderLinkId = "cid-2"),
                    BybitV5BatchCancelOrderItem("BTCUSDT", orderLinkId = "cid-3"))))
  }

  @Test
  fun `several orders are cancelled by the caller's IDs by finding each one's market first`() {
    hold(BybitProductType.spot, "BTCUSDT", "s1", orderLinkId = "cid-spot")
    hold(BybitProductType.linear, "BTCUSDT", "p1", orderLinkId = "cid-perp")
    hold(BybitProductType.linear, "BTCPERP", "c1", BybitV5OrderStatus.Filled, "cid-closed")
    val ids = listOf("cid-spot", "cid-missing", "cid-perp", "cid-closed")

    val results = runBlocking {
      testObj.cancelSeveral(account, OrderIdentifiers.ByClientOrderIds(ids))
    }

    assertThat(results.map { it.identifier }).isEqualTo(ids)
    assertThat(results.map { it.code() })
        .containsExactly(null, ErrorCodes.ORDER_NOT_FOUND, null, ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(client.batchCancels)
        .containsExactlyInAnyOrder(
            BybitV5BatchCancelOrderRequest(
                BybitProductType.spot,
                listOf(BybitV5BatchCancelOrderItem("BTCUSDT", orderLinkId = "cid-spot"))),
            BybitV5BatchCancelOrderRequest(
                BybitProductType.linear,
                listOf(BybitV5BatchCancelOrderItem("BTCUSDT", orderLinkId = "cid-perp"))))
    assertThat(client.working()).isEmpty()
  }

  @Test
  fun `every order of one contract market is cancelled with one request`() {
    hold(BybitProductType.linear, "BTCUSDT", "p-1")
    hold(BybitProductType.linear, "BTCPERP", "c-1")

    runBlocking { testObj.cancelAll(account, OrdersScope.ByInstrument(perp)) }

    assertThat(client.cancelAlls)
        .containsExactly(BybitV5CancelAllOrders(BybitProductType.linear, symbol = "BTCUSDT"))
    assertThat(client.working().map { it.orderId }).containsExactly("c-1")
  }

  @Test
  fun `every order of the account is cancelled across the spot filters, each linear settlement coin and every inverse symbol with an open order`() {
    hold(BybitProductType.inverse, "ETHUSD", "i-1")
    hold(BybitProductType.inverse, "ETHUSD", "i-2")
    hold(BybitProductType.spot, "BTCUSDT", "s-1")
    hold(BybitProductType.linear, "BTCPERP", "c-1")

    runBlocking { testObj.cancelAll(account, OrdersScope.Global) }

    assertThat(client.cancelAlls)
        .containsExactlyInAnyOrder(
            BybitV5CancelAllOrders(BybitProductType.spot),
            BybitV5CancelAllOrders(
                BybitProductType.spot, orderFilter = BybitV5OrderFilter.StopOrder),
            BybitV5CancelAllOrders(
                BybitProductType.spot, orderFilter = BybitV5OrderFilter.tpslOrder),
            BybitV5CancelAllOrders(BybitProductType.linear, settleCoin = "USDT"),
            BybitV5CancelAllOrders(BybitProductType.linear, settleCoin = "USDC"),
            BybitV5CancelAllOrders(BybitProductType.inverse, symbol = "ETHUSD"),
        )
    assertThat(client.working()).isEmpty()
  }

  @Test
  fun `a cancel of every order that fails in one category is reported after the others are tried`() {
    client.before = { call, request ->
      if (call == "cancelAllOrders" && request == BybitV5CancelAllOrders(BybitProductType.spot))
          error("unavailable")
    }

    assertThat(codeOf { testObj.cancelAll(account, OrdersScope.Global) })
        .isEqualTo(ErrorCodes.CANCEL_ALL_FAILED)
    assertThat(client.cancelAlls)
        .containsExactlyInAnyOrder(
            BybitV5CancelAllOrders(BybitProductType.spot),
            BybitV5CancelAllOrders(
                BybitProductType.spot, orderFilter = BybitV5OrderFilter.StopOrder),
            BybitV5CancelAllOrders(
                BybitProductType.spot, orderFilter = BybitV5OrderFilter.tpslOrder),
            BybitV5CancelAllOrders(BybitProductType.linear, settleCoin = "USDT"),
            BybitV5CancelAllOrders(BybitProductType.linear, settleCoin = "USDC"),
        )
  }

  @Test
  fun `failing to find the inverse markets with open orders does not skip the other cancels`() {
    client.before = { call, _ ->
      if (call == "getOrdersPage") throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "unavailable")
    }

    assertThat(codeOf { testObj.cancelAll(account, OrdersScope.Global) })
        .isEqualTo(ErrorCodes.CANCEL_ALL_FAILED)
    assertThat(client.cancelAlls).hasSize(5)
  }

  @Test
  fun `a spot market's cancel of every order tries every filter when one fails, and nothing to cancel is no failure`() {
    val unfiltered = BybitV5CancelAllOrders(BybitProductType.spot, symbol = "BTCUSDT")
    client.before = { call, request ->
      if (call == "cancelAllOrders" && request == unfiltered) error("failure")
    }

    assertThat(codeOf { testObj.cancelAll(account, OrdersScope.ByInstrument(spot)) })
        .isEqualTo(ErrorCodes.CANCEL_ALL_FAILED)
    assertThat(client.cancelAlls)
        .containsExactly(
            unfiltered,
            unfiltered.copy(orderFilter = BybitV5OrderFilter.StopOrder),
            unfiltered.copy(orderFilter = BybitV5OrderFilter.tpslOrder),
        )

    client.before = { call, _ ->
      if (call == "cancelAllOrders") throw bybitRetCodeError(170213, "Order does not exist.")!!
    }
    assertThat(codeOf { testObj.cancelAll(account, OrdersScope.ByInstrument(spot)) }).isNull()
  }

  @Test
  fun `a kind of instrument Bybit's host has none of is not supported`() {
    val future = Instrument.Future("BTC", "USDT", java.time.LocalDate.parse("2026-12-25"))
    val calls =
        listOf<suspend () -> Any?>(
            { testObj.listOpen(account, OrdersScope.ByInstrument(future), null) },
            {
              testObj.listClosed(account, ClosedOrdersQuery(OrdersScope.ByInstrument(future)), null)
            },
            { testObj.listFills(account, FillsQuery.ByInstrument(future), null) },
            { testObj.cancelAll(account, OrdersScope.ByInstrument(future)) },
            {
              testObj.cancelSeveral(
                  account, OrderIdentifiers.ByClientOrderIdsForInstrument(future, listOf("mine")))
            },
            { testObj.get(account, OrderIdentifier.ByClientOrderIdForInstrument(future, "mine")) },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(orderCalls()).isEmpty()
  }

  @Test
  fun `an accepted order is then read as Bybit holds it`() {
    val accepted =
        submit(limit(side = OrderSide.SELL, positionEffect = PositionEffect.OPEN, postOnly = true))

    val read = runBlocking { testObj.get(account, OrderIdentifier.ById(accepted.id)) }

    assertThat(read.id).isEqualTo(accepted.id)
    assertThat(read.state).isEqualTo(OrderState.LIVE)
    assertThat(read.reduceOnly).isEqualTo(false)
    assertThat(read.positionEffect).isEqualTo(PositionEffect.OPEN)
    assertThat(read.type)
        .isEqualTo(Order.Limit(bd("1"), bd("50000"), LimitOrderTif.GTC, postOnly = true))
    assertThat(read.clientOrderId).isNull()
    assertThat(read.origin).isNotNull()
  }
}
