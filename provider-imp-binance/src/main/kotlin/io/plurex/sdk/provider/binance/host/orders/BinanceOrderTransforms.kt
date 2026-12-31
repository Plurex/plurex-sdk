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
 * Converts Binance's orders and trades to the host's orders and fills, and builds their IDs.
 */

/**
 * The Binance API that an instrument trades on, or null if the host does not support that type of
 * instrument.
 */
internal fun Instrument.productOrNull(): BinanceProduct? =
    when (type) {
      InstrumentType.SPOT -> BinanceProduct.spot
      InstrumentType.PERP -> BinanceProduct.usdm
      InstrumentType.PERP_INV -> BinanceProduct.coinm
      InstrumentType.FUTURE,
      InstrumentType.FUTURE_INV,
      InstrumentType.OPTION -> null
    }

/**
 * The Binance API that an instrument trades on. It throws if the host does not support that type of
 * instrument.
 */
internal fun Instrument.product(): BinanceProduct =
    productOrNull()
        ?: throw binanceError(ErrorCodes.NOT_SUPPORTED, "The host binance has no $type markets")

/**
 * The host's ID for an order: the market's name and Binance's order number. Binance's number can be
 * looked up only together with the symbol.
 */
internal fun Long.toOrderId(instrument: Instrument): String =
    MarketOrderId(instrument, toString()).toString()

/**
 * The host's ID for an order in a futures API's algo service. The service numbers its orders
 * separately from the matching engine, so the ID marks the number as belonging to the service.
 */
internal fun Long.toAlgoOrderId(instrument: Instrument): String =
    MarketOrderId(instrument, "$ALGO_ID$this").toString()

/**
 * The algo service's number for this order, or null if the order belongs to the matching engine.
 */
internal fun MarketOrderId.algoId(): Long? =
    nativeId.takeIf { it.startsWith(ALGO_ID) }?.removePrefix(ALGO_ID)?.toLongOrNull()

/** Parses [id], or returns null if this host could not have created it. */
internal fun parseOrderId(id: String): MarketOrderId? =
    marketOrderId(id)?.takeIf {
      val product = it.instrument.productOrNull()
      product != null &&
          (it.nativeId.toLongOrNull() != null ||
              (product != BinanceProduct.spot && it.algoId() != null))
    }

private const val ALGO_ID = "algo-"

/**
 * The host's ID for a trade. Binance numbers the trades of each symbol separately, so the ID
 * includes the symbol.
 */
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
 * Converts Binance's order status to an order state. An expired order was cancelled by Binance.
 * Examples are the unfilled part of an immediate or cancel order, a fill or kill order that could
 * not fill, and an order that would have traded with the same account.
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
 * The side of a hedged position that an order applies to, as Binance names it. A buy opens the long
 * side or closes the short side, and a sell does the opposite. An order with no position effect
 * applies to the single position of an account that is not hedged.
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
 * The spot order type for an order with a trigger. A stop loss triggers when the price moves
 * against the order: up to the trigger for a buy, or down to it for a sell. A take profit triggers
 * when the price moves the other way.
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

/**
 * The futures order type for an order with a trigger. Futures call spot's stop loss a stop. The
 * rules are otherwise the same as for [spotTriggerType].
 */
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

/** Binance's name for the price that a futures trigger is compared with. */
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

/**
 * The direction in which a trigger of [type] is reached. This is the reverse of [spotTriggerType]
 * and [futuresTriggerType].
 */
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
 * Converts a Binance order to the host's order in [instrument].
 *
 * The futures APIs send the average price. For spot it is calculated from the total paid in the
 * quote asset. Binance reports fees with an order's trades and not with the order, so the order has
 * none.
 *
 * The time of the last change is `updateTime` when an order is read or listed, and when it is
 * placed on a futures API. It is the transaction time in spot's response to placing an order, and
 * in the reports of both kinds of stream.
 *
 * If Binance itself created a futures order, the client order ID shows that. An order whose type
 * the host does not support is returned as the type that it now has in the book.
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
            // `TAKE_PROFIT` is a market order on spot and a limit order on futures.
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
 * Converts an algo order to the host's order in [instrument]. The two are one order throughout,
 * both while it waits for its trigger and after it becomes [became] in the matching engine. Once
 * [became] is given, the state and the traded size come from it. The ID, the client order ID, the
 * trigger and the creation time always come from the algo order.
 *
 * An order whose trigger was not reached has traded nothing. If it became an order that cannot be
 * read, the traded size is [traded], from a report of the algo service, if that is given. If
 * neither is available and the order has finished, the result depends on whether Binance sent an
 * average price. Without a price, the order is treated as cancelled. With a price, it did trade but
 * the size is unknown, so this throws.
 *
 * An order that closes a whole position has no size. An order whose type the host does not support,
 * such as a trailing stop, is returned as a market order.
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

/** Whether this algo order could have become [order] in the matching engine. */
internal fun BinanceAlgoOrder.couldBecome(order: BinanceOrder): Boolean {
  val limited = orderType == BinanceOrderType.STOP || orderType == BinanceOrderType.TAKE_PROFIT
  val size = quantity?.takeIf { it.signum() > 0 }
  return symbol == order.symbol &&
      side == order.side &&
      (!limited || order.price == null || price == null || order.price.compareTo(price) == 0) &&
      (size == null || order.origQty == null || order.origQty <= size)
}

/**
 * Converts an algo order's status to an order state, for when the order it became is not known.
 */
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
 * Finds who created a futures order. Binance uses its own client order IDs for the orders that it
 * creates to liquidate a position, to auto-deleverage one or to settle a contract.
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
 * Converts a Binance trade to a fill in [market]. The fee is in the asset that Binance charged it
 * in, and there is no fee entry if nothing was charged. A futures trade also has its realized
 * profit or loss, in the asset that the contract settles in.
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
 * Converts spot's report of a change to the order as it is after the change. The report of a cancel
 * has the client order ID of the cancel request, and has the order's own ID in a separate field.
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

/** Converts a futures API's report of a change to the order as it is after the change. */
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
 * Converts a futures API's report of a change to the algo order as it is after the change. [at] is
 * the time of the change. It is also the creation time, but only if the report is that the order
 * was accepted.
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
