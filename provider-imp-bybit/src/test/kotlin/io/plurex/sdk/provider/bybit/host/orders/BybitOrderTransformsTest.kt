package io.plurex.sdk.provider.bybit.host.orders

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderOrigin
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitSideV5
import io.plurex.sdk.provider.bybit.client.BybitV5Execution
import io.plurex.sdk.provider.bybit.client.BybitV5Order
import io.plurex.sdk.provider.bybit.client.BybitV5OrderStatus
import io.plurex.sdk.provider.bybit.client.BybitV5OrderType
import io.plurex.sdk.provider.bybit.client.BybitV5TriggerBy
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.time.Instant
import org.junit.jupiter.api.Test

class BybitOrderTransformsTest {
  private val perp = Instrument.Perp("BTC", "USDT")
  private val spot = Instrument.Spot("BTC", "USDT")

  private fun bd(value: String) = BigDecimal(value)

  private fun order(
      orderType: BybitV5OrderType = BybitV5OrderType.Limit,
      side: BybitSideV5 = BybitSideV5.Buy,
  ) =
      BybitV5Order(
          category = BybitProductType.linear,
          createdTime = "1700000000000",
          orderStatus = BybitV5OrderStatus.New,
          orderId = "o-1",
          symbol = "BTCUSDT",
          qty = BigDecimal.ONE,
          side = side,
          price = bd("50000"),
          orderType = orderType)

  @Test
  fun `maps documented order statuses`() {
    val expected =
        mapOf(
            BybitV5OrderStatus.Created to OrderState.PENDING,
            BybitV5OrderStatus.New to OrderState.LIVE,
            BybitV5OrderStatus.PartiallyFilled to OrderState.LIVE,
            BybitV5OrderStatus.Untriggered to OrderState.LIVE,
            BybitV5OrderStatus.Triggered to OrderState.LIVE,
            BybitV5OrderStatus.Active to OrderState.LIVE,
            BybitV5OrderStatus.Rejected to OrderState.REJECTED,
            BybitV5OrderStatus.PartiallyFilledCanceled to OrderState.CANCELLED,
            BybitV5OrderStatus.Filled to OrderState.FILLED,
            BybitV5OrderStatus.Cancelled to OrderState.CANCELLED,
            BybitV5OrderStatus.Deactivated to OrderState.CANCELLED)

    assertThat(expected.keys).isEqualTo(BybitV5OrderStatus.entries.toSet())
    expected.forEach { (status, state) -> assertThat(status.toOrderState()).isEqualTo(state) }
  }

  @Test
  fun `createType says who placed an order, and only what it can prove`() {
    val expected =
        mapOf(
            "CreateByLiq" to OrderOrigin.Liquidation,
            "CreateByTakeOver_PassThrough" to OrderOrigin.Liquidation,
            "CreateByUser" to OrderOrigin.User,
            "CreateByAdl_PassThrough" to OrderOrigin.Other("CreateByAdl_PassThrough"),
            "CreateByAdminClosing" to OrderOrigin.Other("CreateByAdminClosing"),
            "CreateBySettle" to OrderOrigin.Other("CreateBySettle"),
            "CreateByStopOrder" to null,
            "" to null,
            null to null)

    expected.forEach { (createType, origin) ->
      val order = order(BybitV5OrderType.Market).copy(createType = createType)

      assertThat(order.toOrder(perp).origin).isEqualTo(origin)
    }
  }

  @Test
  fun `an order carries the instrument it is read in, in its ID and its time`() {
    val usdcPerp = Instrument.Perp("BTC", "USDC")

    val actual = order().copy(symbol = "BTCPERP").toOrder(usdcPerp)

    assertThat(actual.instrument).isEqualTo(usdcPerp)
    assertThat(actual.id).isEqualTo("BTC-USDC-PERP::o-1")
    assertThat(actual.createdAt).isEqualTo(Instant.fromEpochMilliseconds(1700000000000))
    assertThat(actual.side).isEqualTo(OrderSide.BUY)
    assertThat(actual.state).isEqualTo(OrderState.LIVE)
  }

  @Test
  fun `an order's last change is at Bybit's updatedTime, and at no time where Bybit gives none`() {
    val changed = order().copy(updatedTime = "1700000000457").toOrder(perp)

    assertThat(changed.updatedAt).isEqualTo(Instant.fromEpochMilliseconds(1700000000457))
    assertThat(order().toOrder(perp).updatedAt).isNull()
    assertThat(order().copy(updatedTime = "").toOrder(perp).updatedAt).isNull()
    // If a time cannot be read, the whole answer is an error.
    val failure = runCatching { order().copy(updatedTime = "soon").toOrder(perp) }.exceptionOrNull()
    assertThat((failure as ExecutionHostException).error.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `an order Bybit reports without what an order has cannot be used, and nothing is made up for it`() {
    fun codeOf(order: BybitV5Order): String? =
        (runCatching { order.toOrder(perp) }.exceptionOrNull() as? ExecutionHostException)
            ?.error
            ?.code

    // A limit order without a price, an order without a time, and a fee that is not a number.
    assertThat(codeOf(order().copy(price = null))).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(codeOf(order().copy(createdTime = ""))).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(codeOf(order().copy(cumFeeDetail = mapOf("USDT" to ""))))
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    // A market order has no price to report.
    assertThat(order(BybitV5OrderType.Market).copy(price = null).toOrder(perp).type)
        .isEqualTo(Order.Market(MarketSizing.Size(BigDecimal.ONE)))
  }

  @Test
  fun `an execution with no time cannot be used`() {
    val execution =
        BybitV5Execution(
            symbol = "BTCUSDT",
            orderId = "o-1",
            side = BybitSideV5.Buy,
            execId = "e-1",
            execPrice = bd("50000"),
            execQty = BigDecimal.ONE,
            execFee = bd("0.5"),
            execTime = "1700000000000",
            execType = "Trade",
            isMaker = false)

    assertThat(execution.toFill(perp).executedAt)
        .isEqualTo(Instant.fromEpochMilliseconds(1700000000000))
    val undated =
        runCatching { execution.copy(execTime = "").toFill(perp) }.exceptionOrNull()
            as ExecutionHostException
    assertThat(undated.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `what has traded, at what price and for what fees is as Bybit reports it`() {
    val traded =
        order(BybitV5OrderType.Market)
            .copy(
                category = BybitProductType.spot,
                marketUnit = "baseCoin",
                avgPrice = bd("50000"),
                cumExecQty = BigDecimal.ONE,
                cumFeeDetail = mapOf("USDT" to "5"))
            .toOrder(spot)
    val untraded = order().copy(avgPrice = bd("50000"), cumExecQty = BigDecimal.ZERO).toOrder(perp)
    val unreported = order().toOrder(perp)

    assertThat(traded.sizeTraded).isEqualTo(BigDecimal.ONE)
    assertThat(traded.averagePrice).isEqualTo(bd("50000"))
    assertThat(traded.totalFees).isEqualTo(listOf(AssetValue("USDT", bd("5"))))
    assertThat(traded.realizedPnl).isNull()
    assertThat(traded.type).isEqualTo(Order.Market(MarketSizing.Size(BigDecimal.ONE)))
    // An average price is ignored if nothing has traded.
    assertThat(untraded.averagePrice).isNull()
    assertThat(unreported.sizeTraded).isEqualTo(BigDecimal.ZERO)
    assertThat(unreported.averagePrice).isNull()
    assertThat(unreported.totalFees).isEmpty()
  }

  @Test
  fun `the options an order was placed with are what Bybit reports, and absent where it reports none`() {
    val bare = order().toOrder(perp)
    assertThat(bare.reduceOnly).isNull()
    assertThat(bare.positionEffect).isNull()
    assertThat(bare.clientOrderId).isNull()
    assertThat(bare.type).isEqualTo(Order.Limit(BigDecimal.ONE, bd("50000")))

    val limits =
        mapOf(
            "GTC" to (LimitOrderTif.GTC to false),
            "IOC" to (LimitOrderTif.IOC to false),
            "FOK" to (LimitOrderTif.FOK to false),
            "PostOnly" to (LimitOrderTif.GTC to true),
            "RPI" to (null to null),
            "" to (null to null))
    limits.forEach { (timeInForce, expected) ->
      val type = order().copy(timeInForce = timeInForce).toOrder(perp).type as Order.Limit
      assertThat(type.timeInForce to type.postOnly, name = timeInForce).isEqualTo(expected)
    }
    val markets = mapOf("IOC" to MarketOrderTif.IOC, "FOK" to MarketOrderTif.FOK, "GTC" to null)
    markets.forEach { (timeInForce, expected) ->
      val type =
          order(BybitV5OrderType.Market).copy(timeInForce = timeInForce).toOrder(perp).type
              as Order.Market
      assertThat(type.timeInForce, name = timeInForce).isEqualTo(expected)
    }

    assertThat(order().copy(reduceOnly = true).toOrder(perp).reduceOnly).isEqualTo(true)
    assertThat(order().copy(reduceOnly = false).toOrder(perp).reduceOnly).isEqualTo(false)
    assertThat(order().copy(orderLinkId = "").toOrder(perp).clientOrderId).isNull()
    assertThat(order().copy(orderLinkId = "mine").toOrder(perp).clientOrderId).isEqualTo("mine")
    assertThat(order().copy(order_link_id = "mine").toOrder(perp).clientOrderId).isEqualTo("mine")
  }

  @Test
  fun `the position an order is for says whether it opens or closes, by the side it trades`() {
    val expected =
        mapOf(
            (0 to BybitSideV5.Buy) to null,
            (0 to BybitSideV5.Sell) to null,
            (1 to BybitSideV5.Buy) to PositionEffect.OPEN,
            (1 to BybitSideV5.Sell) to PositionEffect.CLOSE,
            (2 to BybitSideV5.Sell) to PositionEffect.OPEN,
            (2 to BybitSideV5.Buy) to PositionEffect.CLOSE,
        )

    expected.forEach { (placed, effect) ->
      val (positionIdx, side) = placed
      val actual = order(side = side).copy(positionIdx = positionIdx).toOrder(perp)
      assertThat(actual.positionEffect, name = "$placed").isEqualTo(effect)
    }
  }

  @Test
  fun `an order with a trigger price is a trigger order, with the direction and reference Bybit reports`() {
    val limit =
        order()
            .copy(
                triggerPrice = bd("49000"),
                triggerDirection = 2,
                triggerBy = BybitV5TriggerBy.MarkPrice,
                timeInForce = "GTC")
            .toOrder(perp)
    val market =
        order(BybitV5OrderType.Market)
            .copy(
                triggerPrice = BigDecimal.ZERO,
                stopPrice = bd("51000"),
                triggerDirection = 1,
                triggerBy = BybitV5TriggerBy.UNKNOWN)
            .toOrder(perp)
    // Bybit gives no direction for a spot order, or gives 0. Neither side then reports a condition.
    val spotSell = order(side = BybitSideV5.Sell).copy(triggerPrice = bd("49000")).toOrder(spot)
    val spotBuy =
        order(side = BybitSideV5.Buy)
            .copy(triggerPrice = bd("49000"), triggerDirection = 0)
            .toOrder(spot)
    // A direction that Bybit does not document is not reported either, on a contract or on spot.
    val unnamed = order().copy(triggerPrice = bd("49000"), triggerDirection = 3).toOrder(perp)
    val untriggered = order().copy(triggerPrice = BigDecimal.ZERO).toOrder(perp)

    assertThat(limit.type)
        .isEqualTo(
            Order.TriggerLimit(
                BigDecimal.ONE,
                bd("50000"),
                Trigger(bd("49000"), TriggerCondition.REF_PRICE_LTE, TriggerReferencePrice.MARK),
                LimitOrderTif.GTC,
                postOnly = false))
    assertThat(market.type)
        .isEqualTo(
            Order.TriggerMarket(
                MarketSizing.Size(BigDecimal.ONE),
                Trigger(bd("51000"), TriggerCondition.REF_PRICE_GTE, null)))
    for (spotOrder in listOf(spotSell, spotBuy)) {
      assertThat((spotOrder.type as Order.TriggerLimit).trigger, name = "${spotOrder.side}")
          .isEqualTo(Trigger(bd("49000"), condition = null, TriggerReferencePrice.LAST_TRADE))
    }
    assertThat((unnamed.type as Order.TriggerLimit).trigger.condition).isNull()
    assertThat(untriggered.type).isEqualTo(Order.Limit(BigDecimal.ONE, bd("50000")))
  }

  @Test
  fun `an order ID names its market and reads back, and anything else is no ID of this host`() {
    val ids =
        mapOf(
            "BTC-USDT-SPOT::1234" to BybitOrderId(spot, "1234"),
            "BTC-USDT-PERP::a-b::c" to BybitOrderId(perp, "a-b::c"),
            "ETH-USD-PERPINV::1" to BybitOrderId(Instrument.PerpInv("ETH", "USD"), "1"),
        )
    ids.forEach { (id, parsed) ->
      assertThat(parseOrderId(id)).isEqualTo(parsed)
      assertThat(parsed.nativeId.toOrderId(parsed.instrument)).isEqualTo(id)
    }

    val future = Instrument.Future("BTC", "USDT", LocalDate.parse("2026-12-25"))
    val none = listOf("", "1234", "::1234", "BTC-USDT-SPOT::", "BTCUSDT::1", "1".toOrderId(future))
    none.forEach { assertThat(parseOrderId(it), name = it).isNull() }
  }
}
