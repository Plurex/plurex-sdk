package io.plurex.sdk.provider.binance.host.orders

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Fill
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.MarketOrderId
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderOrigin
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.TradeRole
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.marketOrderId
import io.plurex.sdk.provider.binance.client.BinanceAccountTrade
import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceAlgoStatus
import io.plurex.sdk.provider.binance.client.BinanceAlgoUpdate
import io.plurex.sdk.provider.binance.client.BinanceExecutionReport
import io.plurex.sdk.provider.binance.client.BinanceOrder
import io.plurex.sdk.provider.binance.client.BinanceOrderStatus
import io.plurex.sdk.provider.binance.client.BinanceOrderTradeUpdate
import io.plurex.sdk.provider.binance.client.BinanceOrderType
import io.plurex.sdk.provider.binance.client.BinancePositionSide
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSide
import io.plurex.sdk.provider.binance.client.BinanceTimeInForce
import io.plurex.sdk.provider.binance.client.BinanceWorkingType
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.host.markets.NamedSymbol
import java.math.BigDecimal
import java.math.MathContext
import kotlin.time.Instant

/*
 * Binance's orders and trades as the host's orders and fills, and the host's names for them.
 */

/** The API of Binance's an instrument trades on, or null for a kind the host has none of. */
internal fun Instrument.productOrNull(): BinanceProduct? =
    when (type) {
      InstrumentType.SPOT -> BinanceProduct.spot
      InstrumentType.PERP -> BinanceProduct.usdm
      InstrumentType.PERP_INV -> BinanceProduct.coinm
      InstrumentType.FUTURE,
      InstrumentType.FUTURE_INV,
      InstrumentType.OPTION -> null
    }

/** The API an instrument trades on; a kind of instrument this host has none of is refused. */
internal fun Instrument.product(): BinanceProduct =
    productOrNull()
        ?: throw binanceError(ErrorCodes.NOT_SUPPORTED, "The host binance has no $type markets")

/**
 * An order's ID as the host gives it: the market's name and Binance's own number for the order,
 * which is one of its symbol and is found only with it.
 */
internal fun Long.toOrderId(instrument: Instrument): String =
    MarketOrderId(instrument, toString()).toString()

/**
 * The ID of an order that a futures API's algo service holds. The service numbers its orders apart
 * from the matching engine, so the ID says that the number is the service's.
 */
internal fun Long.toAlgoOrderId(instrument: Instrument): String =
    MarketOrderId(instrument, "$ALGO_ID$this").toString()

/** The algo service's number for this order, or null for an order of the matching engine. */
internal fun MarketOrderId.algoId(): Long? =
    nativeId.takeIf { it.startsWith(ALGO_ID) }?.removePrefix(ALGO_ID)?.toLongOrNull()

/** What [id] says, or null when it is not an ID this host could have given. */
internal fun parseOrderId(id: String): MarketOrderId? =
    marketOrderId(id)?.takeIf {
      val product = it.instrument.productOrNull()
      product != null &&
          (it.nativeId.toLongOrNull() != null ||
              (product != BinanceProduct.spot && it.algoId() != null))
    }

private const val ALGO_ID = "algo-"

/** A trade's ID as the host gives it: Binance numbers a symbol's trades, so the symbol is in it. */
internal fun fillId(symbol: String, tradeId: Long): String = "$symbol:$tradeId"

internal fun OrderSide.toBinanceSide(): String =
    when (this) {
      OrderSide.BUY -> BinanceSide.BUY
      OrderSide.SELL -> BinanceSide.SELL
    }

private fun orderSide(side: String): OrderSide =
    when (side) {
      BinanceSide.BUY -> OrderSide.BUY
      BinanceSide.SELL -> OrderSide.SELL
      else ->
          throw binanceError(
              ErrorCodes.UPSTREAM_FAILURE, "Binance reported an order with an unknown side: $side")
    }

/**
 * An order's state from Binance's status. One that expired was cancelled by Binance: an immediate
 * order's rest, a fill or kill that could not fill, an order that would have traded with its own
 * account.
 */
internal fun binanceOrderState(status: String): OrderState =
    when (status) {
      BinanceOrderStatus.PENDING_NEW -> OrderState.PENDING
      BinanceOrderStatus.NEW,
      BinanceOrderStatus.PARTIALLY_FILLED,
      BinanceOrderStatus.PENDING_CANCEL -> OrderState.LIVE
      BinanceOrderStatus.FILLED -> OrderState.FILLED
      BinanceOrderStatus.CANCELED,
      BinanceOrderStatus.EXPIRED,
      BinanceOrderStatus.EXPIRED_IN_MATCH -> OrderState.CANCELLED
      BinanceOrderStatus.REJECTED -> OrderState.REJECTED
      else ->
          throw binanceError(
              ErrorCodes.UPSTREAM_FAILURE,
              "Binance reported an order with an unknown status: $status")
    }

/**
 * The side of a hedged position an order is for, as Binance names it: a buy opens the long side and
 * closes the short, and a sell the other way. An order that states no effect is for the one
 * position of an account that is not hedged.
 */
internal fun positionSide(side: OrderSide, effect: PositionEffect?): String =
    when (effect) {
      null -> BinancePositionSide.BOTH
      PositionEffect.OPEN ->
          if (side == OrderSide.BUY) BinancePositionSide.LONG else BinancePositionSide.SHORT
      PositionEffect.CLOSE ->
          if (side == OrderSide.BUY) BinancePositionSide.SHORT else BinancePositionSide.LONG
    }

private fun positionEffect(side: OrderSide, positionSide: String?): PositionEffect? =
    when (positionSide) {
      BinancePositionSide.LONG ->
          if (side == OrderSide.BUY) PositionEffect.OPEN else PositionEffect.CLOSE
      BinancePositionSide.SHORT ->
          if (side == OrderSide.SELL) PositionEffect.OPEN else PositionEffect.CLOSE
      else -> null
    }

/**
 * Spot's order type for an order that waits on a trigger. A stop loss triggers when the price has
 * moved against the order, up to a buy's trigger or down to a sell's, and a take profit when it has
 * moved the other way.
 */
internal fun spotTriggerType(side: OrderSide, condition: TriggerCondition, limit: Boolean): String {
  val against = (side == OrderSide.BUY) == (condition == TriggerCondition.REF_PRICE_GTE)
  return when {
    against && limit -> BinanceOrderType.STOP_LOSS_LIMIT
    against -> BinanceOrderType.STOP_LOSS
    limit -> BinanceOrderType.TAKE_PROFIT_LIMIT
    else -> BinanceOrderType.TAKE_PROFIT
  }
}

/** The futures order type for a trigger: a stop is spot's stop loss, and the rest is as on spot. */
internal fun futuresTriggerType(
    side: OrderSide,
    condition: TriggerCondition,
    limit: Boolean,
): String {
  val against = (side == OrderSide.BUY) == (condition == TriggerCondition.REF_PRICE_GTE)
  return when {
    against && limit -> BinanceOrderType.STOP
    against -> BinanceOrderType.STOP_MARKET
    limit -> BinanceOrderType.TAKE_PROFIT
    else -> BinanceOrderType.TAKE_PROFIT_MARKET
  }
}

/** The price a futures trigger is measured against, as Binance names it. */
internal fun workingType(reference: TriggerReferencePrice?): String =
    when (reference) {
      TriggerReferencePrice.MARK -> BinanceWorkingType.MARK_PRICE
      TriggerReferencePrice.LAST_TRADE -> BinanceWorkingType.CONTRACT_PRICE
      else ->
          throw binanceError(
              ErrorCodes.VALIDATION_FAILED,
              "On Binance, a futures trigger must be on the mark price or the last trade")
    }

private fun triggerReference(workingType: String?): TriggerReferencePrice? =
    when (workingType) {
      BinanceWorkingType.MARK_PRICE -> TriggerReferencePrice.MARK
      BinanceWorkingType.CONTRACT_PRICE -> TriggerReferencePrice.LAST_TRADE
      else -> null
    }

/** The way a trigger of [type] is reached: the reverse of the two above. */
private fun triggerCondition(side: OrderSide, type: String): TriggerCondition {
  val against = type.startsWith("STOP")
  return if ((side == OrderSide.BUY) == against) TriggerCondition.REF_PRICE_GTE
  else TriggerCondition.REF_PRICE_LTE
}

private fun limitTif(timeInForce: String?): LimitOrderTif? =
    when (timeInForce) {
      BinanceTimeInForce.GTC,
      BinanceTimeInForce.GTX -> LimitOrderTif.GTC
      BinanceTimeInForce.IOC -> LimitOrderTif.IOC
      BinanceTimeInForce.FOK -> LimitOrderTif.FOK
      else -> null
    }

/**
 * An order of Binance's as the host's order in [instrument]. What has traded is averaged from what
 * spot says was paid for it, and is the average a futures API states. Binance reports fees with an
 * order's trades and not with the order, so an order has none here. Its last change is at the time
 * Binance gives for one: `updateTime` where the order is read, listed or placed on a futures API,
 * and the time of the transaction where spot answers a placing or either stream reports a change.
 *
 * A futures order Binance made itself says so in the client ID it gave it. An order of a type the
 * host does not place is read as what it now is on the book.
 */
internal fun BinanceOrder.toOrder(instrument: Instrument, createdAt: Instant? = null): Order {
  val spot = instrument.type == InstrumentType.SPOT
  val side = orderSide(this.side)
  val traded = executedQty ?: BigDecimal.ZERO
  val size = origQty ?: BigDecimal.ZERO
  val limitPrice = price ?: BigDecimal.ZERO
  val made =
      createdAt
          ?: (time ?: transactTime ?: updateTime)?.let { Instant.fromEpochMilliseconds(it) }
          ?: throw binanceError(
              ErrorCodes.UPSTREAM_FAILURE, "Binance gave no time for order $orderId")
  val kind = origType ?: type
  fun trigger() =
      Trigger(
          price = stopPrice ?: BigDecimal.ZERO,
          condition = triggerCondition(side, kind),
          reference = if (spot) TriggerReferencePrice.LAST_TRADE else triggerReference(workingType))
  val bySize = MarketSizing.Size(size)
  return Order(
      id = orderId.toOrderId(instrument),
      createdAt = made,
      side = side,
      instrument = instrument,
      state = binanceOrderState(status),
      sizeTraded = traded,
      averagePrice =
          when {
            traded.signum() <= 0 -> null
            avgPrice != null -> avgPrice.takeIf { it.signum() > 0 }
            cummulativeQuoteQty != null && cummulativeQuoteQty.signum() > 0 ->
                cummulativeQuoteQty.divide(traded, MathContext.DECIMAL64).stripTrailingZeros()
            else -> null
          },
      clientOrderId = clientOrderId?.takeIf { it.isNotBlank() },
      origin = if (spot) OrderOrigin.User else futuresOrigin(clientOrderId, kind),
      reduceOnly = if (spot) null else reduceOnly,
      positionEffect = if (spot) null else positionEffect(side, positionSide),
      updatedAt = (updateTime ?: transactTime)?.let { Instant.fromEpochMilliseconds(it) },
      type =
          when (kind) {
            BinanceOrderType.LIMIT ->
                Order.Limit(
                    size,
                    limitPrice,
                    limitTif(timeInForce),
                    postOnly = timeInForce == BinanceTimeInForce.GTX)
            BinanceOrderType.LIMIT_MAKER ->
                Order.Limit(size, limitPrice, LimitOrderTif.GTC, postOnly = true)
            BinanceOrderType.MARKET ->
                Order.Market(
                    origQuoteOrderQty?.takeIf { it.signum() > 0 }?.let { MarketSizing.Notional(it) }
                        ?: bySize,
                    MarketOrderTif.IOC)
            BinanceOrderType.STOP_LOSS -> Order.TriggerMarket(bySize, trigger(), MarketOrderTif.IOC)
            BinanceOrderType.STOP_LOSS_LIMIT,
            BinanceOrderType.TAKE_PROFIT_LIMIT,
            BinanceOrderType.STOP ->
                Order.TriggerLimit(size, limitPrice, trigger(), limitTif(timeInForce), false)
            // Spot's take profit is a market order, and a futures API's a limit order.
            BinanceOrderType.TAKE_PROFIT ->
                if (spot) Order.TriggerMarket(bySize, trigger(), MarketOrderTif.IOC)
                else Order.TriggerLimit(size, limitPrice, trigger(), limitTif(timeInForce), false)
            BinanceOrderType.STOP_MARKET,
            BinanceOrderType.TAKE_PROFIT_MARKET -> Order.TriggerMarket(bySize, trigger())
            else -> Order.Market(bySize.takeIf { size.signum() > 0 })
          },
  )
}

/**
 * An order of the algo service as the host's order in [instrument], which it is for the whole of
 * its life: while it waits for its trigger, and after that as [became], the order it became in the
 * matching engine. So its state, and what it has traded, are those of [became] once there is one,
 * and its ID, its client's ID, its trigger and the time it was made are always its own.
 *
 * An order whose trigger was not reached has traded nothing. Where it became an order and that
 * order cannot be read, it has traded what a report of the service's said, [traded], if there is
 * one. With neither, one that has finished is cancelled where Binance gives no price for a trade;
 * where it gives one the order did trade, and how much cannot be told, so it is a failure to read.
 *
 * An order that closes a whole position has no size, and an order of a type the host does not
 * place, such as a trailing stop, is read as a market order.
 */
internal fun BinanceAlgoOrder.toOrder(
    instrument: Instrument,
    became: BinanceOrder? = null,
    createdAt: Instant? = null,
    traded: BigDecimal? = null,
): Order {
  val side = orderSide(this.side)
  val size = quantity ?: BigDecimal.ZERO
  if (algoStatus == BinanceAlgoStatus.FINISHED &&
      became == null &&
      traded == null &&
      (actualPrice?.signum() ?: 0) > 0)
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE,
          "Algo order $algoId traded, and Binance does not give the order it became")
  val executed =
      when {
        becameOrderId == null -> BigDecimal.ZERO
        became != null -> became.executedQty ?: BigDecimal.ZERO
        else -> traded ?: BigDecimal.ZERO
      }
  val average = if (became != null) became.avgPrice else actualPrice
  val changed = listOfNotNull(updateTime, became?.updateTime ?: became?.transactTime).maxOrNull()
  val made =
      createdAt
          ?: (createTime ?: changed)?.let { Instant.fromEpochMilliseconds(it) }
          ?: throw binanceError(
              ErrorCodes.UPSTREAM_FAILURE, "Binance gave no time for algo order $algoId")
  val sizing = size.takeIf { it.signum() > 0 }?.let { MarketSizing.Size(it) }
  fun trigger() =
      Trigger(
          price = triggerPrice ?: BigDecimal.ZERO,
          condition = triggerCondition(side, orderType),
          reference = triggerReference(workingType))
  return Order(
      id = algoId.toAlgoOrderId(instrument),
      createdAt = made,
      side = side,
      instrument = instrument,
      state =
          if (became != null) binanceOrderState(became.status)
          else binanceAlgoState(algoStatus, filled = executed.signum() > 0 && executed >= size),
      sizeTraded = executed,
      averagePrice = average?.takeIf { executed.signum() > 0 && it.signum() > 0 },
      clientOrderId = clientAlgoId?.takeIf { it.isNotBlank() },
      origin = OrderOrigin.User,
      reduceOnly = if (closePosition == true) true else reduceOnly,
      positionEffect = positionEffect(side, positionSide),
      updatedAt = changed?.let { Instant.fromEpochMilliseconds(it) },
      type =
          when (orderType) {
            BinanceOrderType.STOP,
            BinanceOrderType.TAKE_PROFIT ->
                Order.TriggerLimit(
                    size,
                    price ?: BigDecimal.ZERO,
                    trigger(),
                    limitTif(timeInForce),
                    postOnly = timeInForce == BinanceTimeInForce.GTX)
            BinanceOrderType.STOP_MARKET,
            BinanceOrderType.TAKE_PROFIT_MARKET ->
                Order.TriggerMarket(sizing, trigger(), MarketOrderTif.IOC)
            else -> Order.Market(sizing)
          },
  )
}

/** Whether [order], in the matching engine, is one this algo order could have become. */
internal fun BinanceAlgoOrder.couldBecome(order: BinanceOrder): Boolean {
  val limited = orderType == BinanceOrderType.STOP || orderType == BinanceOrderType.TAKE_PROFIT
  val size = quantity?.takeIf { it.signum() > 0 }
  return symbol == order.symbol &&
      side == order.side &&
      (!limited || order.price == null || price == null || order.price.compareTo(price) == 0) &&
      (size == null || order.origQty == null || order.origQty <= size)
}

/** An algo order's state from its status, where the order it became is not known. */
private fun binanceAlgoState(status: String, filled: Boolean): OrderState =
    when (status) {
      BinanceAlgoStatus.NEW,
      BinanceAlgoStatus.TRIGGERING,
      BinanceAlgoStatus.TRIGGERED -> OrderState.LIVE
      BinanceAlgoStatus.FINISHED -> if (filled) OrderState.FILLED else OrderState.CANCELLED
      BinanceAlgoStatus.CANCELED,
      BinanceAlgoStatus.EXPIRED -> OrderState.CANCELLED
      BinanceAlgoStatus.REJECTED -> OrderState.REJECTED
      else ->
          throw binanceError(
              ErrorCodes.UPSTREAM_FAILURE,
              "Binance reported an algo order with an unknown status: $status")
    }

/**
 * Who made a futures order. Binance gives the orders it makes to liquidate a position, to reduce
 * one against a counterparty and to settle a contract client IDs of its own.
 */
private fun futuresOrigin(clientOrderId: String?, type: String): OrderOrigin {
  val id = clientOrderId.orEmpty()
  return when {
    id.startsWith("autoclose-") || type == BinanceOrderType.LIQUIDATION -> OrderOrigin.Liquidation
    id.startsWith("adl_autoclose") -> OrderOrigin.Other("ADL")
    id.startsWith("settlement_autoclose-") -> OrderOrigin.Other("settlement")
    else -> OrderOrigin.User
  }
}

/**
 * A trade of Binance's as a fill in [market]. Its fee is in whichever asset Binance charged it in,
 * and none is listed where it charged nothing. A futures trade says what it realized, in the asset
 * the contract settles in.
 */
internal fun BinanceAccountTrade.toFill(market: NamedSymbol): Fill {
  val instrument = market.instrument
  val bought = isBuyer ?: buyer
  val made = isMaker ?: maker
  return Fill(
      id = fillId(symbol, id),
      orderId = orderId.toOrderId(instrument),
      instrument = instrument,
      side =
          when (bought) {
            true -> OrderSide.BUY
            false -> OrderSide.SELL
            null ->
                throw binanceError(
                    ErrorCodes.UPSTREAM_FAILURE, "Binance gave no side for trade $id in $symbol")
          },
      executedAt = Instant.fromEpochMilliseconds(time),
      price = price,
      size = qty,
      fees =
          listOfNotNull(
              commissionAsset
                  ?.takeIf { it.isNotBlank() && commission != null && commission.signum() != 0 }
                  ?.let { AssetValue(it, commission ?: BigDecimal.ZERO) }),
      realizedPnl =
          realizedPnl?.let { pnl ->
            (marginAsset?.takeIf { it.isNotBlank() } ?: market.settlementAsset)?.let {
              AssetValue(it, pnl)
            }
          },
      role = made?.let { if (it) TradeRole.MAKER else TradeRole.TAKER },
  )
}

/**
 * Spot's report of a change to an order as the order after it. The report of a cancel is made with
 * an ID of the cancel's own, and names the order's in its place.
 */
internal fun BinanceExecutionReport.toBinanceOrder(): BinanceOrder =
    BinanceOrder(
        symbol = symbol,
        orderId = orderId,
        clientOrderId = originalClientOrderId?.takeIf { it.isNotBlank() } ?: clientOrderId,
        price = price,
        origQty = quantity,
        executedQty = executedQty,
        cummulativeQuoteQty = cumulativeQuoteQty,
        origQuoteOrderQty = quoteOrderQty,
        status = status,
        timeInForce = timeInForce,
        type = type,
        side = side,
        stopPrice = stopPrice,
        time = createdAt,
        transactTime = transactTime,
    )

/** A futures API's report of a change to an order as the order after it. */
internal fun BinanceOrderTradeUpdate.toBinanceOrder(): BinanceOrder =
    BinanceOrder(
        symbol = symbol,
        orderId = orderId,
        clientOrderId = clientOrderId,
        price = price,
        origQty = quantity,
        executedQty = executedQty,
        avgPrice = averagePrice,
        status = status,
        timeInForce = timeInForce,
        type = type,
        origType = originalType,
        side = side,
        stopPrice = stopPrice,
        workingType = workingType,
        reduceOnly = reduceOnly,
        positionSide = positionSide,
        transactTime = tradeTime,
    )

/**
 * A futures API's report of a change to an algo order as the order after it, which says when the
 * change was, [at]. That is when the order was made only where the report is that it was taken.
 */
internal fun BinanceAlgoUpdate.toAlgoOrder(at: Long?): BinanceAlgoOrder =
    BinanceAlgoOrder(
        algoId = algoId,
        clientAlgoId = clientAlgoId,
        orderType = orderType,
        symbol = symbol,
        side = side,
        positionSide = positionSide,
        timeInForce = timeInForce,
        quantity = quantity,
        algoStatus = algoStatus,
        triggerPrice = triggerPrice,
        price = price,
        workingType = workingType,
        reduceOnly = reduceOnly,
        closePosition = closePosition,
        createTime = at.takeIf { algoStatus == BinanceAlgoStatus.NEW },
        updateTime = at,
        actualOrderId = actualOrderId,
        actualPrice = averagePrice,
    )
