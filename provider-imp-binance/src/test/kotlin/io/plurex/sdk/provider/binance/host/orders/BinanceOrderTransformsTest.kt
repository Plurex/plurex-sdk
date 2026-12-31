package io.plurex.sdk.provider.binance.host.orders

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderOrigin
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.TradeRole
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.name
import io.plurex.sdk.provider.binance.FakeBinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BINANCE_JSON
import io.plurex.sdk.provider.binance.client.BinanceAccountTrade
import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceOrder
import io.plurex.sdk.provider.binance.client.BinanceOrderStatus
import io.plurex.sdk.provider.binance.client.BinanceOrderType
import io.plurex.sdk.provider.binance.client.BinancePositionSide
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.decoded
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import io.plurex.sdk.provider.binance.host.markets.NamedSymbol
import io.plurex.sdk.provider.binance.isNumber
import java.math.BigDecimal
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test

/**
 * Tests how Binance's orders and trades are converted to the host's. The spot responses are those
 * that its test network sent. The futures responses come from Binance's documentation, because no
 * key was available to record them with.
 */
class BinanceOrderTransformsTest {
  private val markets = runBlocking { BinanceMarkets(FakeBinanceExchangeInfo()).load() }
  private val spot = market("BTC-USDT-SPOT")
  private val perp = market("BTC-USDT-PERP")
  private val inverse = market("BTC-USD-PERPINV")

  private fun market(name: String): Market = markets.single { it.instrument.name() == name }

  private fun order(name: String): Order = decoded<BinanceOrder>(name).toOrder(spot.instrument)

  /** The `GET /fapi/v1/order` example from Binance's documentation, for a partly filled order. */
  private val futuresOrder =
      """{"avgPrice":"56000.10","clientOrderId":"abc","cumQuote":"112.0002","executedQty":"0.002",
        "orderId":1917641,"origQty":"0.40","origType":"LIMIT","price":"56100","reduceOnly":false,
        "side":"BUY","positionSide":"LONG","status":"PARTIALLY_FILLED","stopPrice":"0",
        "closePosition":false,"symbol":"BTCUSDT","time":1579276756075,"timeInForce":"GTX",
        "type":"LIMIT","updateTime":1579276756075,"workingType":"CONTRACT_PRICE"}"""

  @Test
  fun `a resting spot order is read whole`() {
    val order = order("testnet-order-open.json")

    assertThat(order.id).isEqualTo("BTC-USDT-SPOT::330429")
    assertThat(order.instrument).isEqualTo(Instrument.Spot("BTC", "USDT"))
    assertThat(order.createdAt).isEqualTo(Instant.fromEpochMilliseconds(1796289439263))
    assertThat(order.side).isEqualTo(OrderSide.BUY)
    assertThat(order.state).isEqualTo(OrderState.LIVE)
    assertThat(order.sizeTraded).isNumber("0")
    assertThat(order.averagePrice).isNull()
    assertThat(order.clientOrderId).isEqualTo("plx-t1")
    assertThat(order.origin).isEqualTo(OrderOrigin.User)
    assertThat(order.reduceOnly).isNull()
    assertThat(order.positionEffect).isNull()
    assertThat(order.totalFees).isEmpty()
    val type = order.type as Order.Limit
    assertThat(type.size).isNumber("0.001")
    assertThat(type.price).isNumber("40000")
    assertThat(type.timeInForce).isEqualTo(LimitOrderTif.GTC)
    assertThat(type.postOnly).isEqualTo(false)
  }

  @Test
  fun `a cancelled order keeps the ID it was placed with, and the answer to its cancel names it`() {
    assertThat(order("testnet-order-cancelled.json").state).isEqualTo(OrderState.CANCELLED)
    assertThat(order("testnet-order-cancelled.json").clientOrderId).isEqualTo("plx-t1")
    // The response to the cancel has the cancel's ID, and not the time that the order was created.
    assertThat(decoded<BinanceOrder>("testnet-cancel.json").clientOrderId)
        .isEqualTo("ycJBzHWRE67hihdpKTTGeO")
  }

  @Test
  fun `an order's last change is at Binance's own time for it, and at no time where it gives none`() {
    // When an order is read, `updateTime` is when it was created or, later, when it was cancelled.
    assertThat(order("testnet-order-open.json").updatedAt)
        .isEqualTo(Instant.fromEpochMilliseconds(1796289439263))
    assertThat(order("testnet-order-cancelled.json").updatedAt)
        .isEqualTo(Instant.fromEpochMilliseconds(1796289440735))
    assertThat(order("testnet-order-cancelled.json").createdAt)
        .isEqualTo(Instant.fromEpochMilliseconds(1796289439263))
    // Spot's response to placing an order has the transaction time and no `updateTime`.
    assertThat(order("testnet-market-result.json").updatedAt)
        .isEqualTo(Instant.fromEpochMilliseconds(1796289764748))
    // A futures order has `updateTime`, like a spot order that is read.
    assertThat(
            BINANCE_JSON.decodeFromString<BinanceOrder>(futuresOrder)
                .toOrder(perp.instrument)
                .updatedAt)
        .isEqualTo(Instant.fromEpochMilliseconds(1579276756075))
    val untimed =
        BinanceOrder(symbol = "BTCUSDT", orderId = 1, status = "NEW", type = "LIMIT", side = "BUY")
    assertThat(
            untimed
                .toOrder(spot.instrument, createdAt = Instant.fromEpochMilliseconds(5))
                .updatedAt)
        .isNull()
  }

  @Test
  fun `the answer to placing a market order is the order, made when Binance took it`() {
    val order = order("testnet-market-result.json")

    assertThat(order.id).isEqualTo("BTC-USDT-SPOT::331768")
    assertThat(order.createdAt).isEqualTo(Instant.fromEpochMilliseconds(1796289764748))
    assertThat(order.state).isEqualTo(OrderState.FILLED)
    assertThat(order.sizeTraded).isNumber("0.0002")
    // 11.115982 was paid for 0.0002.
    assertThat(order.averagePrice).isNumber("55579.91")
    // Binance reports a market order as good till cancelled, but it fills at once or is cancelled.
    assertThat(order.type)
        .isEqualTo(Order.Market(MarketSizing.Size(BigDecimal("0.00020000")), MarketOrderTif.IOC))
  }

  @Test
  fun `a market order sized in the quote asset says so`() {
    val type = order("testnet-market-quote-full.json").type as Order.Market
    assertThat((type.sizing as MarketSizing.Notional).notional).isNumber("11")
  }

  @Test
  fun `a fill or kill that could not fill expired, which is cancelled`() {
    val order = order("testnet-fok-expired.json")
    assertThat(order.state).isEqualTo(OrderState.CANCELLED)
    assertThat((order.type as Order.Limit).timeInForce).isEqualTo(LimitOrderTif.FOK)
  }

  @Test
  fun `every status of Binance's is a state, and one it does not document is not guessed`() {
    assertThat(binanceOrderState(BinanceOrderStatus.NEW)).isEqualTo(OrderState.LIVE)
    assertThat(binanceOrderState(BinanceOrderStatus.PARTIALLY_FILLED)).isEqualTo(OrderState.LIVE)
    assertThat(binanceOrderState(BinanceOrderStatus.PENDING_CANCEL)).isEqualTo(OrderState.LIVE)
    assertThat(binanceOrderState(BinanceOrderStatus.PENDING_NEW)).isEqualTo(OrderState.PENDING)
    assertThat(binanceOrderState(BinanceOrderStatus.FILLED)).isEqualTo(OrderState.FILLED)
    assertThat(binanceOrderState(BinanceOrderStatus.CANCELED)).isEqualTo(OrderState.CANCELLED)
    assertThat(binanceOrderState(BinanceOrderStatus.EXPIRED)).isEqualTo(OrderState.CANCELLED)
    assertThat(binanceOrderState(BinanceOrderStatus.EXPIRED_IN_MATCH))
        .isEqualTo(OrderState.CANCELLED)
    assertThat(binanceOrderState(BinanceOrderStatus.REJECTED)).isEqualTo(OrderState.REJECTED)
    assertThat(runCatching { binanceOrderState("SOMETHING_NEW") }.isFailure).isEqualTo(true)
  }

  @Test
  fun `a spot take profit above the market is a sell that waits for the price to rise`() {
    // Placed on the test network with the price near 55,500. It was accepted and is waiting.
    val order = order("testnet-tp-result.json")
    val type = order.type as Order.TriggerMarket

    assertThat(order.state).isEqualTo(OrderState.LIVE)
    assertThat(type.trigger.price).isNumber("70000")
    assertThat(type.trigger.condition).isEqualTo(TriggerCondition.REF_PRICE_GTE)
    assertThat(type.trigger.reference).isEqualTo(TriggerReferencePrice.LAST_TRADE)
  }

  @Test
  fun `a trigger's way and side name spot's order type, and are read back from it`() {
    val gte = TriggerCondition.REF_PRICE_GTE
    val lte = TriggerCondition.REF_PRICE_LTE
    assertThat(spotTriggerType(OrderSide.SELL, lte, limit = false))
        .isEqualTo(BinanceOrderType.STOP_LOSS)
    assertThat(spotTriggerType(OrderSide.SELL, gte, limit = false))
        .isEqualTo(BinanceOrderType.TAKE_PROFIT)
    assertThat(spotTriggerType(OrderSide.BUY, gte, limit = true))
        .isEqualTo(BinanceOrderType.STOP_LOSS_LIMIT)
    assertThat(spotTriggerType(OrderSide.BUY, lte, limit = true))
        .isEqualTo(BinanceOrderType.TAKE_PROFIT_LIMIT)

    for (side in OrderSide.entries) for (condition in listOf(gte, lte)) {
      val native =
          decoded<BinanceOrder>("testnet-tp-result.json")
              .copy(
                  side = side.toBinanceSide(),
                  type = spotTriggerType(side, condition, limit = true),
                  price = BigDecimal("50000"))
      val read = native.toOrder(spot.instrument).type as Order.TriggerLimit
      assertThat(read.trigger.condition).isEqualTo(condition)
    }
  }

  @Test
  fun `a futures order says its average price, its side of a hedged position and post only`() {
    val order = BINANCE_JSON.decodeFromString<BinanceOrder>(futuresOrder).toOrder(perp.instrument)

    assertThat(order.id).isEqualTo("BTC-USDT-PERP::1917641")
    assertThat(order.state).isEqualTo(OrderState.LIVE)
    assertThat(order.sizeTraded).isNumber("0.002")
    assertThat(order.averagePrice).isNumber("56000.1")
    assertThat(order.reduceOnly).isEqualTo(false)
    assertThat(order.positionEffect).isEqualTo(PositionEffect.OPEN)
    assertThat(order.origin).isEqualTo(OrderOrigin.User)
    val type = order.type as Order.Limit
    assertThat(type.timeInForce).isEqualTo(LimitOrderTif.GTC)
    assertThat(type.postOnly).isEqualTo(true)
  }

  @Test
  fun `the side of a hedged position is named from the order's side and effect, and read back`() {
    assertThat(positionSide(OrderSide.BUY, null)).isEqualTo(BinancePositionSide.BOTH)
    assertThat(positionSide(OrderSide.BUY, PositionEffect.OPEN)).isEqualTo(BinancePositionSide.LONG)
    assertThat(positionSide(OrderSide.SELL, PositionEffect.CLOSE))
        .isEqualTo(BinancePositionSide.LONG)
    assertThat(positionSide(OrderSide.SELL, PositionEffect.OPEN))
        .isEqualTo(BinancePositionSide.SHORT)
    assertThat(positionSide(OrderSide.BUY, PositionEffect.CLOSE))
        .isEqualTo(BinancePositionSide.SHORT)

    val native = BINANCE_JSON.decodeFromString<BinanceOrder>(futuresOrder)
    assertThat(
            native
                .copy(side = "SELL", positionSide = "LONG")
                .toOrder(perp.instrument)
                .positionEffect)
        .isEqualTo(PositionEffect.CLOSE)
    assertThat(native.copy(positionSide = "BOTH").toOrder(perp.instrument).positionEffect).isNull()
  }

  @Test
  fun `an order Binance made itself says so in its client ID`() {
    val native = BINANCE_JSON.decodeFromString<BinanceOrder>(futuresOrder)
    assertThat(
            native.copy(clientOrderId = "autoclose-1700000000000").toOrder(perp.instrument).origin)
        .isEqualTo(OrderOrigin.Liquidation)
    assertThat(native.copy(clientOrderId = "adl_autoclose").toOrder(perp.instrument).origin)
        .isEqualTo(OrderOrigin.Other("ADL"))
  }

  @Test
  fun `spot's trades are fills, with the fee where one was charged`() {
    val fills =
        decoded<List<BinanceAccountTrade>>("testnet-mytrades.json").map {
          it.toFill(NamedSymbol(spot))
        }

    val bought = fills.first()
    assertThat(bought.id).isEqualTo("BTCUSDT:58104")
    assertThat(bought.orderId).isEqualTo("BTC-USDT-SPOT::331768")
    assertThat(bought.side).isEqualTo(OrderSide.BUY)
    assertThat(bought.role).isEqualTo(TradeRole.TAKER)
    assertThat(bought.price).isNumber("55579.91")
    assertThat(bought.size).isNumber("0.0002")
    assertThat(bought.executedAt).isEqualTo(Instant.fromEpochMilliseconds(1796289764748))
    // The test network charges no fee, so the fill has no fee entry.
    assertThat(bought.fees).isEmpty()
    assertThat(bought.realizedPnl).isNull()
    assertThat(fills.last().side).isEqualTo(OrderSide.SELL)

    val charged =
        decoded<List<BinanceAccountTrade>>("testnet-mytrades.json")
            .first()
            .copy(commission = BigDecimal("0.0000002"))
            .toFill(NamedSymbol(spot))
    assertThat(charged.fees).containsExactly(AssetValue("BTC", BigDecimal("0.0000002")))
  }

  @Test
  fun `a futures trade says its side and role its own way, and what it realized`() {
    // The `GET /dapi/v1/userTrades` example from Binance's documentation.
    val trade =
        BINANCE_JSON.decodeFromString<BinanceAccountTrade>(
            """{"symbol":"BTCUSD_PERP","id":20,"orderId":7,"pair":"BTCUSD","side":"SELL",
              "price":"8800","qty":"1","realizedPnl":"0.00012","marginAsset":"BTC",
              "baseQty":"0.01136364","commission":"0.00000454","commissionAsset":"BTC",
              "time":1569514978020,"positionSide":"BOTH","buyer":false,"maker":true}""")
    val fill = trade.toFill(NamedSymbol(inverse))

    assertThat(fill.id).isEqualTo("BTCUSD_PERP:20")
    assertThat(fill.orderId).isEqualTo("BTC-USD-PERPINV::7")
    assertThat(fill.side).isEqualTo(OrderSide.SELL)
    assertThat(fill.role).isEqualTo(TradeRole.MAKER)
    assertThat(fill.fees).containsExactly(AssetValue("BTC", BigDecimal("0.00000454")))
    assertThat(fill.realizedPnl).isEqualTo(AssetValue("BTC", BigDecimal("0.00012")))
  }

  @Test
  fun `an algo order whose trigger was not reached has traded nothing, whatever Binance's example says`() {
    // The unchanged example. The order was cancelled while it was waiting, but still has an actual
    // size.
    val cancelled = algo("").toOrder(perp.instrument)
    assertThat(cancelled.state).isEqualTo(OrderState.CANCELLED)
    assertThat(cancelled.sizeTraded).isNumber("0")
    assertThat(cancelled.averagePrice).isNull()

    val waits = algo(""""algoStatus":"NEW"""").toOrder(perp.instrument)
    assertThat(waits.state).isEqualTo(OrderState.LIVE)
    assertThat(waits.sizeTraded).isNumber("0")
  }

  @Test
  fun `an algo order that finished claims no trade that Binance does not show`() {
    val finished = """"algoStatus":"FINISHED","actualOrderId":"77""""

    val untraded = algo(finished).toOrder(perp.instrument)
    assertThat(untraded.state).isEqualTo(OrderState.CANCELLED)
    assertThat(untraded.sizeTraded).isNumber("0")

    // The order has a trade price, but nothing says how much of it traded.
    val traded = runCatching {
      algo("""$finished,"actualPrice":"74990"""").toOrder(perp.instrument)
    }
    assertThat((traded.exceptionOrNull() as ExecutionHostException).error.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `every status of an algo order is a state, and one Binance does not document is not guessed`() {
    fun state(status: String, became: String = "", traded: String? = null) =
        algo(""""algoStatus":"$status","actualOrderId":"$became"""")
            .toOrder(perp.instrument, traded = traded?.toBigDecimal())
            .state

    assertThat(state("NEW")).isEqualTo(OrderState.LIVE)
    assertThat(state("TRIGGERING")).isEqualTo(OrderState.LIVE)
    assertThat(state("TRIGGERED", "77")).isEqualTo(OrderState.LIVE)
    assertThat(state("FINISHED", "77", "0.01")).isEqualTo(OrderState.FILLED)
    assertThat(state("FINISHED", "77", "0.004")).isEqualTo(OrderState.CANCELLED)
    assertThat(state("CANCELED")).isEqualTo(OrderState.CANCELLED)
    assertThat(state("EXPIRED")).isEqualTo(OrderState.CANCELLED)
    assertThat(state("REJECTED")).isEqualTo(OrderState.REJECTED)
    assertThat(runCatching { state("PAUSED") }.exceptionOrNull())
        .isNotNull()
        .isInstanceOf(ExecutionHostException::class)
  }

  @Test
  fun `an algo order that closes a whole position has no size, and a trailing stop is a market order`() {
    val closes =
        algo(""""algoStatus":"NEW","orderType":"STOP_MARKET","quantity":"0","closePosition":true""")
            .toOrder(perp.instrument)
    assertThat((closes.type as Order.TriggerMarket).sizing).isNull()
    assertThat(closes.reduceOnly).isEqualTo(true)

    val trails =
        algo(""""algoStatus":"NEW","orderType":"TRAILING_STOP_MARKET","triggerPrice":""""")
            .toOrder(perp.instrument)
    assertThat(trails.type).isInstanceOf(Order.Market::class)
    assertThat(trails.state).isEqualTo(OrderState.LIVE)
  }

  @Test
  fun `an order's ID is read back only as one this host gave`() {
    assertThat(parseOrderId("BTC-USDT-SPOT::330429")?.nativeId).isEqualTo("330429")
    assertThat(parseOrderId("BTC-USDT-SPOT::abc")).isNull()
    assertThat(parseOrderId("BTC-USDT-PERP::330429")?.algoId()).isNull()
    assertThat(parseOrderId("BTC-USDT-PERP::algo-2146760")?.algoId()).isEqualTo(2146760L)
    assertThat(parseOrderId("BTC-USDT-PERP::algo-")).isNull()
    // Spot has no algo service.
    assertThat(parseOrderId("BTC-USDT-SPOT::algo-2146760")).isNull()
    assertThat(parseOrderId("330429")).isNull()
    assertThat(parseOrderId("BTC-USDT-FUT_20261225::1")).isNull()
    assertThat(Instrument.Perp("BTC", "USDT").product()).isEqualTo(BinanceProduct.usdm)
    assertThat(Instrument.PerpInv("BTC", "USD").productOrNull()).isEqualTo(BinanceProduct.coinm)
  }

  /**
   * The `GET /fapi/v1/algoOrder` example from Binance's documentation, with the changes in [but].
   */
  private fun algo(but: String): BinanceAlgoOrder {
    val order =
        BINANCE_JSON.parseToJsonElement(
            """{"algoId":2146760,"clientAlgoId":"6B2I9XVcJpCjqPAJ4YoFX7","algoType":"CONDITIONAL",
              "orderType":"TAKE_PROFIT","symbol":"BNBUSDT","side":"SELL","positionSide":"BOTH",
              "timeInForce":"GTC","quantity":"0.01","algoStatus":"CANCELED","actualOrderId":"",
              "actualPrice":"0.00000","actualType":"LIMIT","actualQty":"0.01",
              "triggerPrice":"750.000","price":"750.000","icebergQuantity":"null",
              "tpOrderType":"","selfTradePreventionMode":"EXPIRE_MAKER",
              "workingType":"CONTRACT_PRICE","priceMatch":"NONE","closePosition":false,
              "priceProtect":false,"reduceOnly":false,"createTime":1750485492076,
              "updateTime":1750514545091,"triggerTime":0,"goodTillDate":0}""")
    val changes = BINANCE_JSON.parseToJsonElement("{$but}")
    return BINANCE_JSON.decodeFromJsonElement(JsonObject(order.jsonObject + changes.jsonObject))
  }
}
