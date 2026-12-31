package io.plurex.sdk.provider.bybit.host.orders

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Fill
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.MarketOrderId
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.TradeRole
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.marketOrderId
import io.plurex.sdk.execution.name
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitSideV5
import io.plurex.sdk.provider.bybit.client.BybitV5Execution
import io.plurex.sdk.provider.bybit.client.BybitV5Order
import io.plurex.sdk.provider.bybit.client.BybitV5OrderStatus
import io.plurex.sdk.provider.bybit.client.BybitV5OrderType
import io.plurex.sdk.provider.bybit.client.BybitV5TimeInForce
import io.plurex.sdk.provider.bybit.client.BybitV5TriggerBy
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.client.bybitMarketSizing
import io.plurex.sdk.provider.bybit.client.bybitOrderOrigin
import java.math.BigDecimal
import kotlin.time.Instant

/**
 * The host's order ID: the market's name, then Bybit's own ID, as in `BTC-USDT-PERP::1234`. The
 * market is part of the ID because Bybit finds an order only within a category. Callers should
 * treat the ID as opaque.
 */
internal fun String.toOrderId(instrument: Instrument): String =
    MarketOrderId(instrument, this).toString()

/** A parsed order ID of this host: the market of the order and Bybit's own ID for it. */
internal typealias BybitOrderId = MarketOrderId

/** Parses an order ID, or returns null if this host could not have issued [id]. */
internal fun parseOrderId(id: String): BybitOrderId? =
    marketOrderId(id)?.takeIf { it.instrument.categoryOrNull() != null }

/** Bybit's category for the instrument, or null if this host has no markets of that kind. */
internal fun Instrument.categoryOrNull(): BybitProductType? =
    when (type) {
      InstrumentType.SPOT -> BybitProductType.spot
      InstrumentType.PERP -> BybitProductType.linear
      InstrumentType.PERP_INV -> BybitProductType.inverse
      InstrumentType.FUTURE,
      InstrumentType.FUTURE_INV,
      InstrumentType.OPTION -> null
    }

/**
 * Bybit's category for the instrument. A kind of instrument that this host does not have is
 * refused.
 */
internal fun Instrument.category(): BybitProductType =
    categoryOrNull()
        ?: throw bybitError(ErrorCodes.NOT_SUPPORTED, "The host bybit has no $type markets")

internal fun OrderSide.toBybitSide(): BybitSideV5 =
    when (this) {
      OrderSide.BUY -> BybitSideV5.Buy
      OrderSide.SELL -> BybitSideV5.Sell
    }

internal fun BybitSideV5.toOrderSide(): OrderSide =
    when (this) {
      BybitSideV5.Buy -> OrderSide.BUY
      BybitSideV5.Sell -> OrderSide.SELL
    }

internal fun BybitV5OrderStatus.toOrderState(): OrderState =
    when (this) {
      BybitV5OrderStatus.Created -> OrderState.PENDING
      BybitV5OrderStatus.Filled -> OrderState.FILLED
      BybitV5OrderStatus.Rejected -> OrderState.REJECTED
      BybitV5OrderStatus.Cancelled,
      BybitV5OrderStatus.PartiallyFilledCanceled,
      BybitV5OrderStatus.Deactivated -> OrderState.CANCELLED
      else -> OrderState.LIVE
    }

/**
 * Converts an order in [instrument] from Bybit's format. Its options are only those that Bybit
 * reports. An option that Bybit leaves out is null.
 */
internal fun BybitV5Order.toOrder(instrument: Instrument): Order {
  val side = side.toOrderSide()
  val triggerPrice =
      triggerPrice?.takeIf { it.signum() > 0 } ?: stopPrice?.takeIf { it.signum() > 0 }
  val trigger =
      triggerPrice?.let {
        Trigger(
            price = it,
            condition =
                when (triggerDirection) {
                  1 -> TriggerCondition.REF_PRICE_GTE
                  2 -> TriggerCondition.REF_PRICE_LTE
                  // Bybit reports no trigger direction for a spot order, and no other field shows
                  // it. The condition is therefore left out rather than guessed.
                  else -> null
                },
            reference =
                when (triggerBy) {
                  BybitV5TriggerBy.LastPrice -> TriggerReferencePrice.LAST_TRADE
                  BybitV5TriggerBy.IndexPrice -> TriggerReferencePrice.INDEX
                  BybitV5TriggerBy.MarkPrice -> TriggerReferencePrice.MARK
                  // Spot reports no reference price, and can only trigger on the last traded price.
                  BybitV5TriggerBy.UNKNOWN,
                  null -> TriggerReferencePrice.LAST_TRADE.takeIf { instrument is Instrument.Spot }
                },
        )
      }
  val isMarket = orderType == BybitV5OrderType.Market
  val type =
      when {
        isMarket && trigger != null ->
            Order.TriggerMarket(
                bybitMarketSizing(instrument, qty, marketUnit), trigger, marketTimeInForce())
        isMarket ->
            Order.Market(bybitMarketSizing(instrument, qty, marketUnit), marketTimeInForce())
        trigger != null ->
            Order.TriggerLimit(qty, limitPrice(), trigger, limitTimeInForce(), postOnly())
        else -> Order.Limit(qty, limitPrice(), limitTimeInForce(), postOnly())
      }
  return Order(
      id = orderId.toOrderId(instrument),
      createdAt = Instant.fromEpochMilliseconds(createdAtMillis()),
      side = side,
      instrument = instrument,
      state = orderStatus.toOrderState(),
      // If Bybit reports no traded size, nothing has traded.
      sizeTraded = cumExecQty ?: BigDecimal.ZERO,
      averagePrice =
          avgPrice?.takeIf { (cumExecQty ?: BigDecimal.ZERO).signum() > 0 && it.signum() > 0 },
      totalFees = cumFeeDetail?.map { (asset, amount) -> AssetValue(asset, fee(amount)) }.orEmpty(),
      // Bybit reports a blank ID for an order that was placed without a client order ID.
      clientOrderId = (orderLinkId ?: order_link_id)?.takeIf { it.isNotEmpty() },
      origin = bybitOrderOrigin(createType),
      reduceOnly = reduceOnly,
      positionEffect = positionEffect(side),
      updatedAt = updatedAtMillis()?.let { Instant.fromEpochMilliseconds(it) },
      type = type,
  )
}

/**
 * The price of a limit order. If Bybit leaves it out, the answer cannot be used. It is never read
 * as a price of zero.
 */
private fun BybitV5Order.limitPrice(): BigDecimal =
    price
        ?: throw bybitError(
            ErrorCodes.UPSTREAM_FAILURE, "Bybit reported the limit order $orderId with no price")

private fun BybitV5Order.fee(amount: String): BigDecimal =
    amount.toBigDecimalOrNull()
        ?: throw bybitError(
            ErrorCodes.UPSTREAM_FAILURE,
            "Bybit reported order $orderId with the fee '$amount', which is not a number")

/** When Bybit created the order, in milliseconds. */
internal fun BybitV5Order.createdAtMillis(): Long = bybitMillis(createdTime, "order $orderId")

/**
 * When Bybit last changed the order, in milliseconds. Null if Bybit gives no time or a blank one,
 * and the order then has no time of last change.
 */
internal fun BybitV5Order.updatedAtMillis(): Long? =
    updatedTime
        ?.takeIf { it.isNotEmpty() }
        ?.let { bybitMillis(it, "the last change of order $orderId") }

/** When the execution happened, in milliseconds. */
internal fun BybitV5Execution.executedAtMillis(): Long = bybitMillis(execTime, "execution $execId")

/**
 * Parses a time from Bybit, in milliseconds. A time that cannot be read is an error, so that it is
 * never replaced by the epoch.
 */
internal fun bybitMillis(time: String, of: String): Long =
    time.toLongOrNull()
        ?: throw bybitError(
            ErrorCodes.UPSTREAM_FAILURE,
            "Bybit reported the time of $of as '$time', which cannot be read")

/**
 * Whether an order opens or closes one side of a hedged position, from the side that it trades.
 * Null for an order on a one-way position, which is placed without an effect.
 */
private fun BybitV5Order.positionEffect(side: OrderSide): PositionEffect? =
    when (positionIdx) {
      1 -> if (side == OrderSide.BUY) PositionEffect.OPEN else PositionEffect.CLOSE
      2 -> if (side == OrderSide.SELL) PositionEffect.OPEN else PositionEffect.CLOSE
      else -> null
    }

/**
 * Bybit has post only as a separate time in force. Such an order rests like one that is good till
 * cancelled.
 */
private fun BybitV5Order.limitTimeInForce(): LimitOrderTif? =
    when (timeInForce) {
      BybitV5TimeInForce.GTC.name,
      BybitV5TimeInForce.PostOnly.name -> LimitOrderTif.GTC
      BybitV5TimeInForce.IOC.name -> LimitOrderTif.IOC
      BybitV5TimeInForce.FOK.name -> LimitOrderTif.FOK
      else -> null
    }

/** Null exactly when [limitTimeInForce] is null. */
private fun BybitV5Order.postOnly(): Boolean? =
    limitTimeInForce()?.let { timeInForce == BybitV5TimeInForce.PostOnly.name }

private fun BybitV5Order.marketTimeInForce(): MarketOrderTif? =
    when (timeInForce) {
      BybitV5TimeInForce.IOC.name -> MarketOrderTif.IOC
      BybitV5TimeInForce.FOK.name -> MarketOrderTif.FOK
      else -> null
    }

/** A fee without a currency is in the market's settlement asset. */
internal fun BybitV5Execution.toFill(instrument: Instrument): Fill {
  val feeAsset =
      feeCurrency.takeIf { it.isNotBlank() }
          ?: if (instrument.type == InstrumentType.PERP_INV) instrument.base else instrument.quote
  return Fill(
      id = execId,
      orderId = orderId.toOrderId(instrument),
      instrument = instrument,
      side = side.toOrderSide(),
      executedAt = Instant.fromEpochMilliseconds(executedAtMillis()),
      price = execPrice,
      size = execQty,
      fees = if (execFee.signum() == 0) emptyList() else listOf(AssetValue(feeAsset, execFee)),
      role = if (isMaker) TradeRole.MAKER else TradeRole.TAKER,
  )
}
