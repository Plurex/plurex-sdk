package io.plurex.sdk.provider.valr.host.orders

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Fill
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketOrderId
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.marketOrderId
import io.plurex.sdk.provider.valr.VALR_INSTRUMENT_TYPES
import io.plurex.sdk.provider.valr.client.ValrAccountTrade
import io.plurex.sdk.provider.valr.client.ValrHistoryOrder
import io.plurex.sdk.provider.valr.client.ValrMarketSide
import io.plurex.sdk.provider.valr.client.ValrOpenOrder
import io.plurex.sdk.provider.valr.client.ValrOrderTypes
import io.plurex.sdk.provider.valr.client.ValrStatusOrder
import io.plurex.sdk.provider.valr.client.ValrStatusTypes
import io.plurex.sdk.provider.valr.client.valrError
import java.math.BigDecimal
import java.math.MathContext
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException
import kotlin.time.Instant

/**
 * The host's order ID: the market's name, then VALR's own ID, as in `BTC-ZAR-SPOT::1234`. The
 * market is part of the ID because VALR finds an order only within a pair. Callers should treat the
 * ID as opaque.
 */
internal fun String.toOrderId(instrument: Instrument): String =
    MarketOrderId(instrument, this).toString()

/** A parsed order ID of this host: the market of the order and VALR's own ID for it. */
internal typealias ValrOrderId = MarketOrderId

/** Parses an order ID, or returns null if this host could not have issued [id]. */
internal fun parseOrderId(id: String): ValrOrderId? =
    marketOrderId(id)?.takeIf { it.instrument.type in VALR_INSTRUMENT_TYPES }

private val ORDER_STATES =
    mapOf(
        ValrStatusTypes.ACTIVE to OrderState.LIVE,
        ValrStatusTypes.PLACED to OrderState.LIVE,
        ValrStatusTypes.PARTIALLY_FILLED to OrderState.LIVE,
        ValrStatusTypes.ORDER_MODIFIED to OrderState.LIVE,
        ValrStatusTypes.REPRICED_DUE_TO_SLIPPAGE to OrderState.LIVE,
        ValrStatusTypes.ORDER_PRICE_MODIFIED_DUE_TO_SLIPPAGE_LIMITS to OrderState.LIVE,
        ValrStatusTypes.INSTANT_ORDER_BALANCE_RESERVED to OrderState.PENDING,
        ValrStatusTypes.FILLED to OrderState.FILLED,
        ValrStatusTypes.INSTANT_ORDER_COMPLETED to OrderState.FILLED,
        ValrStatusTypes.FAILED to OrderState.REJECTED,
        ValrStatusTypes.INSTANT_ORDER_BALANCE_RESERVE_FAILED to OrderState.REJECTED,
        ValrStatusTypes.CANCELLED to OrderState.CANCELLED,
        ValrStatusTypes.EXPIRED to OrderState.CANCELLED,
        ValrStatusTypes.PARTIALLY_FILLED_DUE_TO_SLIPPAGE to OrderState.CANCELLED,
        ValrStatusTypes.PARTIALLY_FILLED_AND_CANCELLED_DUE_TO_SLIPPAGE to OrderState.CANCELLED)

/** The order state for one of VALR's order statuses. An unknown status counts as working. */
internal fun String.toOrderState(): OrderState = ORDER_STATES[this] ?: OrderState.LIVE

/** The order in [instrument], or null if this host does not know its type. */
internal fun ValrStatusOrder.toOrder(instrument: Instrument): Order? =
    valrOrder(
        instrument = instrument,
        nativeId = orderId,
        type = orderType,
        side = orderSide,
        status = orderStatusType,
        createdAt = orderCreatedAt,
        updatedAt = orderUpdatedAt,
        size = originalQuantity,
        price = originalPrice,
        stopPrice = stopPrice,
        sizeTraded = originalQuantity - remainingQuantity,
        customerOrderId = customerOrderId,
        marketSizing = valrMarketSizing(originalPrice, originalQuantity),
    )

/**
 * The order in [instrument]. Only orders that rest are open, so any type other than a stop is read
 * as a limit order. If VALR gives no size or no remaining size, this throws, because neither is
 * guessed.
 */
internal fun ValrOpenOrder.toOrder(instrument: Instrument): Order {
  val size =
      originalQuantity
          ?: quantity
          ?: throw valrError(ErrorCodes.UPSTREAM_FAILURE, "VALR gave open order $orderId no size")
  // The account stream sends the remaining size as `quantity`. REST has a separate field for it.
  val remaining =
      remainingQuantity
          ?: quantity
          ?: throw valrError(
              ErrorCodes.UPSTREAM_FAILURE, "VALR gave open order $orderId no remaining quantity")
  val isStop = type == ValrOrderTypes.STOP_LOSS_LIMIT || type == ValrOrderTypes.TAKE_PROFIT_LIMIT
  val isLimit = type in LIMIT_TYPES
  return checkNotNull(
      valrOrder(
          instrument = instrument,
          nativeId = orderId,
          type = if (isStop || isLimit) type else ValrOrderTypes.LIMIT,
          side = side,
          status = status,
          createdAt = createdAt,
          updatedAt = updatedAt,
          size = size,
          price = price,
          stopPrice = stopPrice,
          sizeTraded = size - remaining,
          customerOrderId = customerOrderId,
          marketSizing = null,
          // An unknown type shows nothing about the options of the order.
          options = if (isStop || isLimit) options(type, instrument) else Options(null, null),
      ))
}

/** The order in [instrument], or null if this host does not know its type. */
internal fun ValrHistoryOrder.toOrder(instrument: Instrument): Order? {
  val traded = originalQuantity - remainingQuantity
  return valrOrder(
      instrument = instrument,
      nativeId = orderId,
      type = orderType,
      side = orderSide,
      status = orderStatusType,
      createdAt = orderCreatedAt,
      updatedAt = orderUpdatedAt,
      size = originalQuantity,
      price = originalPrice,
      stopPrice = stopPrice,
      sizeTraded = traded,
      customerOrderId = customerOrderId,
      marketSizing = valrMarketSizing(originalPrice, originalQuantity),
      averagePrice = averagePrice.takeIf { traded.signum() > 0 && it.signum() > 0 },
      fees = fees(),
  )
}

internal fun ValrHistoryOrder.fees(): List<AssetValue> =
    if (totalFee.signum() != 0) listOf(AssetValue(feeCurrency, totalFee)) else emptyList()

private val LIMIT_TYPES =
    setOf(
        ValrOrderTypes.LIMIT,
        ValrOrderTypes.SIMPLE,
        ValrOrderTypes.LIMIT_REDUCE_ONLY,
        ValrOrderTypes.LIMIT_POST_ONLY)

private val MARKET_TYPES = setOf(ValrOrderTypes.MARKET, ValrOrderTypes.MARKET_REDUCE_ONLY)

/** The options that an order was placed with. An option that VALR does not report is null. */
internal class Options(val reduceOnly: Boolean?, val postOnly: Boolean?)

/**
 * Reads the options of an order from the name of its type. VALR reports them only there, and only
 * if one is set. If the type names no option, both are unknown. A spot market has no reduce only,
 * so on spot that option is known to be off.
 */
internal fun options(type: String, instrument: Instrument): Options {
  val notOnSpot = false.takeIf { instrument.type == InstrumentType.SPOT }
  return when (type) {
    ValrOrderTypes.LIMIT_REDUCE_ONLY,
    ValrOrderTypes.MARKET_REDUCE_ONLY -> Options(reduceOnly = true, postOnly = null)
    ValrOrderTypes.LIMIT_POST_ONLY -> Options(reduceOnly = notOnSpot, postOnly = true)
    else -> Options(reduceOnly = notOnSpot, postOnly = null)
  }
}

/**
 * Builds an SDK order from the fields that VALR's order formats share. VALR reports no time in
 * force, no origin, and no reference price for a stop. [updatedAt] is VALR's time of the last
 * change, or null if VALR gives none. Returns null if [type] is unknown. Throws if a stop order has
 * no stop price, because the price is never guessed.
 */
private fun valrOrder(
    instrument: Instrument,
    nativeId: String,
    type: String,
    side: String,
    status: String,
    createdAt: String,
    updatedAt: String?,
    size: BigDecimal,
    price: BigDecimal,
    stopPrice: BigDecimal?,
    sizeTraded: BigDecimal,
    customerOrderId: String?,
    marketSizing: MarketSizing?,
    averagePrice: BigDecimal? = null,
    fees: List<AssetValue> = emptyList(),
    options: Options = options(type, instrument),
): Order? {
  val orderSide = valrOrderSide(side)
  val orderType =
      when (type) {
        in LIMIT_TYPES -> Order.Limit(size = size, price = price, postOnly = options.postOnly)
        ValrOrderTypes.STOP_LOSS_LIMIT,
        ValrOrderTypes.TAKE_PROFIT_LIMIT ->
            Order.TriggerLimit(
                size = size,
                price = price,
                trigger =
                    Trigger(
                        price =
                            stopPrice
                                ?: throw valrError(
                                    ErrorCodes.UPSTREAM_FAILURE,
                                    "VALR gave stop order $nativeId no stop price"),
                        condition = valrStopTypeToTriggerCondition(type, orderSide)),
                postOnly = options.postOnly,
            )
        in MARKET_TYPES -> Order.Market(sizing = marketSizing)
        else -> return null
      }
  return Order(
      id = nativeId.toOrderId(instrument),
      createdAt = valrInstant(createdAt),
      side = orderSide,
      instrument = instrument,
      state = status.toOrderState(),
      sizeTraded = sizeTraded,
      averagePrice = averagePrice,
      totalFees = fees,
      clientOrderId = customerOrderId?.takeIf { it.isNotEmpty() },
      reduceOnly = options.reduceOnly,
      updatedAt = valrUpdatedAt(updatedAt),
      type = orderType,
  )
}

/**
 * A stop loss fires when the price moves against the order's side, and a take profit when it moves
 * in its favour. The stop loss of a buy fires at or above the stop price, and its take profit at or
 * below.
 */
internal fun valrStopTypeToTriggerCondition(type: String, side: OrderSide): TriggerCondition =
    when (type) {
      ValrOrderTypes.TAKE_PROFIT_LIMIT ->
          if (side == OrderSide.BUY) TriggerCondition.REF_PRICE_LTE
          else TriggerCondition.REF_PRICE_GTE
      else ->
          if (side == OrderSide.BUY) TriggerCondition.REF_PRICE_GTE
          else TriggerCondition.REF_PRICE_LTE
    }

/**
 * VALR does not document this, but it was observed. A market order placed by quote amount reports
 * that amount as `originalPrice`. One placed by base amount reports an `originalPrice` of 0 and the
 * amount as `originalQuantity`.
 */
internal fun valrMarketSizing(
    originalPrice: BigDecimal,
    originalQuantity: BigDecimal,
): MarketSizing? =
    when {
      originalPrice.signum() > 0 -> MarketSizing.Notional(originalPrice)
      originalQuantity.signum() > 0 -> MarketSizing.Size(originalQuantity)
      else -> null
    }

/** Converts a trade of the account to a fill. VALR does not report who was the maker. */
internal fun ValrAccountTrade.toFill(instrument: Instrument): Fill {
  val tradeSide = side ?: throw valrError(ErrorCodes.UPSTREAM_FAILURE, "VALR trade $id has no side")
  return Fill(
      id = id,
      orderId = orderId.toOrderId(instrument),
      instrument = instrument,
      side = valrOrderSide(tradeSide),
      executedAt = valrInstant(tradedAt),
      price = price,
      size = quantity,
      fees = if (fee.signum() == 0) emptyList() else listOf(AssetValue(feeCurrency, fee)),
      role = null,
  )
}

/**
 * This order with the size, fees and average price from its trades. Fees are added up by asset. The
 * traded size is never less than the reported one.
 */
internal fun Order.withTrades(trades: Collection<ValrAccountTrade>): Order {
  val traded = trades.sumOf { it.quantity }
  if (traded.signum() <= 0) return this
  return copy(
      sizeTraded = maxOf(sizeTraded, traded),
      averagePrice = trades.sumOf { it.price * it.quantity }.divide(traded, MathContext.DECIMAL128),
      totalFees =
          trades
              .groupBy { it.feeCurrency }
              .map { (asset, assetTrades) -> AssetValue(asset, assetTrades.sumOf { it.fee }) }
              .filter { it.value.signum() != 0 },
  )
}

internal fun valrOrderSide(side: String): OrderSide =
    try {
      ValrMarketSide.fromString(side).toOrderSide()
    } catch (e: IllegalArgumentException) {
      throw valrError(
          ErrorCodes.UPSTREAM_FAILURE,
          "VALR reported an order with an unknown side: $side",
          cause = e)
    }

/** When VALR last changed an order, or null if VALR gives no time or a blank one. */
internal fun valrUpdatedAt(timestamp: String?): Instant? =
    timestamp?.takeIf { it.isNotBlank() }?.let { valrInstant(it) }

/** Parses one of VALR's timestamps, which are in ISO 8601 with a time zone. */
internal fun valrInstant(timestamp: String): Instant =
    try {
      Instant.fromEpochMilliseconds(ZonedDateTime.parse(timestamp).toInstant().toEpochMilli())
    } catch (e: DateTimeParseException) {
      throw valrError(
          ErrorCodes.UPSTREAM_FAILURE,
          "VALR sent the time '$timestamp', which cannot be read",
          cause = e)
    }
