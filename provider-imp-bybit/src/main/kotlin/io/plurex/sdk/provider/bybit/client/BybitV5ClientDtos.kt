@file:UseSerializers(BigDecimalSerializer::class, BigDecimalEmptyStringSerializer::class)

package io.plurex.sdk.provider.bybit.client

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.OrderOrigin
import io.plurex.sdk.provider.lib.json.*
import java.math.BigDecimal
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.Json

val BYBIT_PERP_QUOTE_ASSETS = listOf("USDC", "USDT")

@Serializable
data class PositionModeSet(
    val category: BybitProductType,
    val symbol: String? = null,
    val coin: String? = null,
    val mode: Int
)

@Serializable
data class BybitLeverageSet(
    val category: BybitProductType,
    val symbol: String,
    val buyLeverage: String,
    val sellLeverage: String
)

@Serializable
data class BybitCategoryListResult<T>(
    val category: BybitProductType? = null,
    val list: List<T>,
    val nextPageCursor: String? = null
)

@Serializable
data class BybitV5Execution(
    val symbol: String,
    val orderId: String,
    val side: BybitSideV5,
    val execId: String,
    @Serializable(with = BigDecimalSerializer::class) val execPrice: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val execQty: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val execFee: BigDecimal,
    val execTime: String,
    val execType: String,
    val feeCurrency: String = "",
    val isMaker: Boolean
)

@Serializable data class BybitListResult<T>(val list: List<T>, val nextPageCursor: String? = null)

@Serializable
data class BybitV5TransactionLogEntry(
    val id: String = "",
    val symbol: String = "",
    val category: String = "",
    val side: String = "",
    val transactionTime: String = "",
    val type: String = "",
    val transSubType: String = "",
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val qty: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val size: BigDecimal? = null,
    val currency: String = "",
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val tradePrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val funding: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val fee: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val cashFlow: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val change: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val cashBalance: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val feeRate: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val bonusChange: BigDecimal? = null,
    val tradeId: String = "",
    val orderId: String = "",
    val orderLinkId: String = "",
)

@Serializable
data class BybitSizeFilter(
    val basePrecision: BigDecimal? = null,
    val quotePrecision: BigDecimal? = null,
    val minOrderQty: BigDecimal? = null,
    val maxOrderQty: BigDecimal? = null,
    val minOrderAmt: BigDecimal? = null,
    val minNotionalValue: BigDecimal? = null,
    val maxOrderAmt: BigDecimal? = null,
    val qtyStep: BigDecimal? = null
)

@Serializable
data class BybitPriceFilter(
    @Serializable(with = BigDecimalSerializer::class) val tickSize: BigDecimal,
)

/**
 * The instrument statuses that Bybit documents. [BybitInstrument.status] keeps the text that Bybit
 * sent, so that an unknown status can still be read.
 */
object BybitV5InstrumentStatus {
  /** A contract in its pre-market. */
  const val PreLaunch = "PreLaunch"

  /** A contract that has not opened for trading. */
  const val PendingOpen = "PendingOpen"
  const val Trading = "Trading"

  /** A dated contract that has stopped trading and is being delivered. */
  const val Delivering = "Delivering"
  const val Closed = "Closed"
}

/**
 * One entry of instruments-info. [deliveryTime] is when a dated contract is delivered. It is zero
 * on a perpetual, unless the perpetual is being delisted. [fundingInterval] is in minutes. The
 * interval and the funding rate limits are zero on a contract that has no funding.
 */
@Serializable
data class BybitInstrument(
    val symbol: String,
    val baseCoin: String,
    val quoteCoin: String,
    val lotSizeFilter: BybitSizeFilter,
    val priceFilter: BybitPriceFilter,
    val settleCoin: String? = null,
    val contractType: BybitContractType? = null,
    /** Bybit's name for the kind of asset, such as a share. Empty if Bybit gives none. */
    val symbolType: String? = null,
    val status: String? = null,
    val leverageFilter: BybitV5LeverageFilter? = null,
    @Serializable(with = LongEmptyStringSerializer::class) val deliveryTime: Long? = null,
    val fundingInterval: Int? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val upperFundingRate: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val lowerFundingRate: BigDecimal? = null,
)

@Serializable
data class BybitV5LeverageFilter(
    @Serializable(with = BigDecimalSerializer::class) val minLeverage: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val maxLeverage: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val leverageStep: BigDecimal,
)

enum class BybitProductType {
  spot,
  linear,
  inverse,
  option
}

enum class BybitContractType {
  InversePerpetual,
  LinearPerpetual,
  LinearFutures,
  InverseFutures
}

enum class BybitSideV5 {
  Buy,
  Sell
}

@Serializable
data class BybitV5ApiKeyInformation(
    val apiKey: String,
    val readOnly: Int, // 1 = read only, 0 = read/write
    val permissions: BybitV5ApiKeyPermissions,
    val expiredAt: String,
    val userID: Int,
)

@Serializable
data class BybitV5ApiKeyPermissions(
    val Spot: List<String> = emptyList(),
    val ContractTrade: List<String> = emptyList(),
    val Options: List<String> = emptyList(),
    val Wallet: List<String> = emptyList(),
    val Derivatives: List<String> = emptyList(),
    val CopyTrading: List<String> = emptyList(),
    val BlockTrade: List<String> = emptyList(),
    val Exchange: List<String> = emptyList(),
    val NFT: List<String> = emptyList(),
)

object BybitV5Permissions {
  const val SPOT_TRADE = "SpotTrade"
  const val CONTRACT_ORDER = "Order"
  const val CONTRACT_POSITION = "Position"
  const val OPTIONS_TRADE = "OptionsTrade"
  const val DERIVATIVES_TRADE = "DerivativesTrade"
}

enum class BybitV5OrderStatus {
  Created, // order has been accepted by the system but not yet put through the matching engine
  New, // order has been placed successfully
  Rejected,
  PartiallyFilled,
  PartiallyFilledCanceled, // Only spot has this order status
  Filled,
  Cancelled, // In derivatives, orders with this status may have an executed qty
  Untriggered,
  Triggered,
  Deactivated,
  Active // order has been triggered and the new active order has been successfully placed. Is the
  // final state of a successful conditional order
}

enum class BybitV5OrderType {
  Market,
  Limit
}

enum class BybitV5MarketUnit {
  baseCoin,
  quoteCoin
}

/**
 * Who placed an order, if [createType] proves it: the user, a liquidation by Bybit, or Bybit for
 * another reason (deleveraging, a forced close or a delivery). Null for every other value.
 */
internal fun bybitOrderOrigin(createType: String?): OrderOrigin? =
    when (createType) {
      "CreateByLiq",
      "CreateByTakeOver_PassThrough" -> OrderOrigin.Liquidation
      "CreateByUser" -> OrderOrigin.User
      "CreateByAdl_PassThrough",
      "CreateByAdminClosing",
      "CreateBySettle" -> OrderOrigin.Other(createType)
      else -> null
    }

/**
 * The requested size of a market order. The qty of a derivative is in contracts. The qty of a spot
 * order is in [marketUnit], and the result is null without it because the unit is unknown.
 */
internal fun bybitMarketSizing(
    instrument: Instrument,
    qty: BigDecimal,
    marketUnit: String?
): MarketSizing? =
    if (instrument.type != InstrumentType.SPOT) {
      MarketSizing.Size(qty)
    } else {
      when (marketUnit) {
        BybitV5MarketUnit.baseCoin.name -> MarketSizing.Size(qty)
        BybitV5MarketUnit.quoteCoin.name -> MarketSizing.Notional(qty)
        else -> null
      }
    }

@Serializable
enum class BybitV5TriggerBy {
  @SerialName("LastPrice") LastPrice,
  @SerialName("IndexPrice") IndexPrice,
  @SerialName("MarkPrice") MarkPrice,
  @SerialName("") UNKNOWN
}

enum class BybitV5TimeInForce {
  GTC, // GoodTillCancel
  IOC, // ImmediateOrCancel
  FOK, // FillOrKill
  PostOnly,
}

enum class BybitV5OrderFilter {
  Order,
  tpslOrder,
  StopOrder
}

enum class BybitV5StopOrderType {
  TakeProfit,
  StopLoss,
  TrailingStop,
  Stop,
  PartialTakeProfit,
  PartialStopLoss,
  tpslOrder, // spot TP/SL order
}

@Serializable
data class BybitV5NewOrder(
    val category: BybitProductType,
    val symbol: String,
    val side: BybitSideV5,
    val orderType: BybitV5OrderType,
    val marketUnit: BybitV5MarketUnit? = null,
    val orderFilter: BybitV5OrderFilter? = null,
    @Serializable(with = BigDecimalSerializer::class) val qty: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val price: BigDecimal? = null,
    val isLeverage: Int = 0,
    val triggerDirection: Int? =
        null, // Trigger direction. 1: market rise to trigger, 2: market fall to trigger
    @Serializable(with = BigDecimalSerializer::class) val triggerPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalSerializer::class) val takeProfit: BigDecimal? = null,
    @Serializable(with = BigDecimalSerializer::class) val stopLoss: BigDecimal? = null,
    @Serializable(with = BigDecimalSerializer::class) val tpLimitPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalSerializer::class) val slLimitPrice: BigDecimal? = null,
    val tpOrderType: BybitV5StopOrderType? = null,
    val slOrderType: BybitV5OrderType? = null,
    val triggerBy: BybitV5TriggerBy? = null,
    val timeInForce: BybitV5TimeInForce? = null,
    val orderLinkId: String? = null,
    val closeOnTrigger: Boolean? = null,
    @SerialName("reduceOnly") val reduce_only: Boolean? = null,
    val positionIdx: Int? = null
)

@Serializable
data class BybitV5CancelOrder(
    val category: BybitProductType,
    val symbol: String,
    val orderId: String? = null,
    val orderLinkId: String? = null,
    /**
     * Spot only: which kind of order to look for. Without it, Bybit looks among the working orders.
     */
    val orderFilter: BybitV5OrderFilter? = null,
)

@Serializable
data class BybitV5BatchCancelOrderRequest(
    val category: BybitProductType,
    val request: List<BybitV5BatchCancelOrderItem>,
)

@Serializable
data class BybitV5BatchCancelOrderItem(
    val symbol: String,
    val orderId: String? = null,
    val orderLinkId: String? = null,
)

@Serializable
data class BybitV5BatchCancelResponse(
    val list: List<BybitV5BatchCancelResultItem> = emptyList(),
)

@Serializable
data class BybitV5BatchCancelResultItem(
    val category: BybitProductType? = null,
    val symbol: String? = null,
    val orderId: String? = null,
    val orderLinkId: String? = null,
)

@Serializable
data class BybitV5BatchRetExtInfo(
    val list: List<BybitV5BatchRetExtInfoItem> = emptyList(),
)

@Serializable
data class BybitV5BatchRetExtInfoItem(
    val code: Int = 0,
    val msg: String = "",
)

data class BybitV5BatchCancelResult(
    val list: List<BybitV5BatchCancelResultItem> = emptyList(),
    val extInfo: List<BybitV5BatchRetExtInfoItem> = emptyList(),
)

@Serializable
data class BybitV5CancelAllOrders(
    val category: BybitProductType,
    val symbol: String? = null,
    val baseCoin: String? = null,
    val settleCoin: String? = null,
    val orderFilter: BybitV5OrderFilter? = null,
)

@Serializable
data class BybitV5CancelAllResponse(
    val list: List<BybitV5CancelAllOrderResponse>? = null,
    val success: String? = null,
)

@Serializable
data class BybitV5CancelAllOrderResponse(
    val orderId: String? = null,
    val orderLinkId: String? = null,
)

@Serializable data class BybitV5OrderResponse(val orderId: String, val orderLinkId: String? = null)

@Serializable
data class BybitV5Order(
    val category: BybitProductType? = null,
    /** Spot market orders only: the unit of [qty], `baseCoin` or `quoteCoin`. */
    val marketUnit: String? = null,
    @SerialName("orderLinkId") val orderLinkId: String? = null,
    val order_link_id: String? = null,
    /** The last traded price when the order was placed. Blank if Bybit gives none. */
    val lastPriceOnCreated: String? = null,
    val createdTime: String,
    /**
     * When Bybit last changed the order, in milliseconds. Blank or absent if Bybit gives no time.
     */
    val updatedTime: String? = null,
    val orderStatus: BybitV5OrderStatus,
    val orderId: String,
    val symbol: String,
    @Serializable(with = BigDecimalSerializer::class) val qty: BigDecimal,
    val side: BybitSideV5,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val price: BigDecimal? = null,
    val isLeverage: String? =
        null, // Whether to borrow. Unified spot only. 0: false, 1: true. . Normal spot is not
    // supported, always 0
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val avgPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val leavesQty: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val leavesValue: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val cumExecQty: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val cumExecValue: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val cumExecFee: BigDecimal? = null,
    val cumFeeDetail: Map<String, String>? = null,
    val orderType: BybitV5OrderType,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val triggerPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val stopPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val takeProfit: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val stopLoss: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val tpLimitPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val slLimitPrice: BigDecimal? = null,
    val triggerDirection: Int? = null, // Trigger direction. 1: rise, 2: fall
    val triggerBy: BybitV5TriggerBy? = null,
    /** What created the order. Absent on spot. It is text because Bybit adds new values. */
    val createType: String? = null,
    /** The value the order was placed with. */
    val reduceOnly: Boolean? = null,
    /**
     * The [BybitV5TimeInForce] the order was placed with. It is text because Bybit adds new values.
     */
    val timeInForce: String? = null,
    /** The position the order is for: 0 is one-way, 1 is the hedged long, 2 is the hedged short. */
    val positionIdx: Int? = null,
)

enum class BybitV5MarginMode {
  ISOLATED_MARGIN,
  REGULAR_MARGIN,
  PORTFOLIO_MARGIN,
}

@Serializable
data class BybitV5AccountInfo(
    val unifiedMarginStatus:
        Int, // 1: normal, 2: unified margin linear, options, 3: unified margin linear, options,
    // spot
    val marginMode: BybitV5MarginMode,
)

enum class BybitV5AccountType {
  SPOT,
  CONTRACT,
  OPTION,
  UNIFIED,
  FUND
}

@Serializable
data class BybitV5WalletBalance(
    val accountType: BybitV5AccountType,
    val accountLTV: BigDecimal?,
    val accountIMRate: BigDecimal?,
    val accountMMRate: BigDecimal?,
    val totalEquity: BigDecimal?, // In USD
    val totalWalletBalance: BigDecimal?, // In USD
    val totalMarginBalance: BigDecimal?, // In USD
    val totalAvailableBalance: BigDecimal?, // In USD
    val totalInitialMargin: BigDecimal?, // In USD
    val totalMaintenanceMargin: BigDecimal?, // In USD
    val coin: List<BybitV5WalletCoinBalance>
)

@Serializable
data class BybitV5WalletCoinBalance(
    val coin: String,
    @Serializable(with = BigDecimalSerializer::class) val equity: BigDecimal, // In USD?
    @Serializable(with = BigDecimalSerializer::class)
    val usdValue: BigDecimal, // 0 if it cannot be collateral
    @Serializable(with = BigDecimalSerializer::class) val walletBalance: BigDecimal,
    val free: BigDecimal? = null,
    val locked: BigDecimal? = null,
    val bonus: BigDecimal? = null,
    @Serializable(with = BigDecimalSerializer::class) val borrowAmount: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val availableToBorrow: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val availableToWithdraw: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val accruedInterest: BigDecimal,
    val totalOrderIM: BigDecimal?,
    @Serializable(with = BigDecimalSerializer::class) val totalPositionIM: BigDecimal,
    val totalPositionMM: BigDecimal?,
    @Serializable(with = BigDecimalSerializer::class) val unrealisedPnl: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val cumRealisedPnl: BigDecimal,
    /** Whether Bybit takes the coin as collateral. */
    val marginCollateral: Boolean? = null,
    /** Whether the account's owner has the coin switched on as collateral. */
    val collateralSwitch: Boolean? = null,
) {
  fun countsAsCollateral(): Boolean = marginCollateral != false && collateralSwitch != false
}

@Serializable
data class BybitV5CoinsBalance(
    val accountType: BybitV5AccountType,
    val balance: List<BybitV5CoinBalance>
)

@Serializable
data class BybitV5CoinBalance(
    val coin: String,
    @Serializable(with = BigDecimalSerializer::class) val walletBalance: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val transferBalance: BigDecimal,
)

@Serializable
data class BybitV5Position(
    val positionIdx: Int, // 0: one-way position, 1: hedge position buy, 2: hedge position sell
    val riskId: Int,
    val symbol: String,
    val side: BybitSideV5? = null,
    @Serializable(with = BigDecimalSerializer::class) val size: BigDecimal,
    val avgPrice: BigDecimal?,
    val positionValue: BigDecimal?,
    val leverage: BigDecimal?,
    val markPrice: BigDecimal?,
    val unrealisedPnl: BigDecimal? = null,
    val liqPrice: BigDecimal?,
    val bustPrice: BigDecimal?,
    val positionBalance: BigDecimal?,
    val takeProfit: BigDecimal?,
    val stopLoss: BigDecimal?,
    val trailingStop: BigDecimal?,
    @Serializable(with = LongEmptyStringSerializer::class) val createdTime: Long?,
    @Serializable(with = LongEmptyStringSerializer::class) val updatedTime: Long?,
    val positionIM: BigDecimal? // Initial margin
)

@Serializable data class BybitV5LoanAccount(val loanAccountList: List<BybitV5LoanAccountCoin>)

@Serializable
data class BybitV5LoanAccountCoin(
    val tokenId: String,
    @Serializable(with = BigDecimalSerializer::class) val loan: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val locked: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val total: BigDecimal,
)

@Serializable
data class BybitV5CurrencyCollateralInfo(
    val currency: String,
    @Serializable(with = BigDecimalSerializer::class) val hourlyBorrowRate: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val maxBorrowingAmount: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val freeBorrowingLimit: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val borrowAmount: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val freeBorrowingAmount: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val availableToBorrow: BigDecimal,
    val borrowable: Boolean,
    @Serializable(with = BigDecimalSerializer::class) val borrowUsageRate: BigDecimal,
    val marginCollateral: Boolean,
    val collateralSwitch: Boolean,
    @Serializable(with = BigDecimalSerializer::class) val collateralRatio: BigDecimal
)

@Serializable
data class BybitV5Response<T>(
    val retCode: Int,
    val retMsg: String,
    val result: T?,
    val retExtInfo: BybitV5BatchRetExtInfo? = null,
    val time: Long? = null,
) {
  fun check(): T {
    bybitRetCodeError(retCode, retMsg)?.let { throw it }
    return result
        ?: throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "Bybit's answer had no result in it")
  }
}

/** The error for a Bybit retCode, or null when the code means success. */
internal fun bybitRetCodeError(retCode: Int, retMsg: String): ExecutionHostException? {
  fun error(code: String, message: String) = bybitError(code, message, retCode, retMsg)
  return when (retCode) {
    // The position mode or the leverage already has the requested value, so this is a success.
    0,
    110025,
    110043 -> null
    10001 ->
        // Request parameter error
        if (retMsg == "position idx not match position mode")
            error(
                ErrorCodes.REJECTED,
                "The order does not match the position mode set at Bybit for this market")
        else error(ErrorCodes.REJECTED, "$retCode $retMsg")

    10006,
    10018,
    10429 -> error(ErrorCodes.RATE_LIMITED, retMsg)
    // Bybit did not finish, so the order or the cancel may have happened. These codes are never
    // reported as a refusal, because a program that is told of a refusal would send the request
    // again.
    10000, // Server Timeout
    170007, // Timeout waiting for response from backend server
    170146, // Order creation timeout
    170147, // Order cancellation timeout
    170310 -> // Order modification timeout
    error(ErrorCodes.UPSTREAM_TIMEOUT, retMsg)
    429, // The trading service is experiencing a high server load
    10016, // Server error
    170001, // Internal error
    170032, // Network error
    170035, // Submitted to the system for processing
    170212, // Cancel order request processing
    170234, // System Error
    3400214 -> // Server error, please try again later
    error(ErrorCodes.UPSTREAM_FAILURE, retMsg)
    110072,
    170141 -> error(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID, retMsg)
    110008,
    110010,
    170142 -> error(ErrorCodes.ORDER_ALREADY_CLOSED, retMsg)
    // An unknown key, a signature that does not match the key's secret, and an expired key.
    10003,
    10004,
    33004 -> error(ErrorCodes.CREDENTIAL_REJECTED, retMsg)
    // A key without the permission, and a key used from an IP address that it is not bound to.
    10005,
    10010 -> error(ErrorCodes.ACCESS_DENIED, retMsg)

    110004,
    110044,
    110007,
    110012,
    110052,
    170033,
    175003,
    175006,
    176015,
    170131 -> error(ErrorCodes.INSUFFICIENT_FUNDS, retMsg)

    170143,
    170213,
    175007,
    110001 -> error(ErrorCodes.ORDER_NOT_FOUND, retMsg)

    // A portfolio margin account has no leverage to set. Bybit turns leverage off for the account.
    110038 ->
        error(
            ErrorCodes.REJECTED,
            "Leverage is off for the account at Bybit, which uses portfolio margin: it can " +
                "only be turned on at Bybit")

    else -> error(ErrorCodes.REJECTED, "$retCode $retMsg")
  }
}

/**
 * A failure of the client, as an SDK error. [retCode] and [retMsg] are the ones Bybit answered
 * with, if it did.
 */
internal fun bybitError(
    code: String,
    message: String,
    retCode: Int? = null,
    retMsg: String? = null,
    cause: Throwable? = null,
    retryAfter: Duration? = null,
    instruments: List<Instrument> = emptyList(),
): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(
            code = code,
            message = message,
            nativeCode = retCode?.toString(),
            nativeDescription = retMsg,
            retryAfter = retryAfter,
            instruments = instruments),
        cause)

@Serializable
data class BybitV5ResponseEmpty(
    val retCode: Int,
    val retMsg: String,
    val retExtInfo: BybitV5BatchRetExtInfo? = null,
    val time: Long? = null,
)

private val json = Json {
  coerceInputValues = true
  ignoreUnknownKeys = true
  encodeDefaults = true
  explicitNulls = false
}

/**
 * The error code for a response with no Bybit answer in its body, from the HTTP status. Bybit
 * answers 401 with an empty body to a key that it cannot parse. A well-formed key that it does not
 * know gets 10003 instead.
 */
@PublishedApi
internal fun HttpResponse.statusCode(): String =
    when (status.value) {
      401 -> ErrorCodes.CREDENTIAL_REJECTED
      403 -> ErrorCodes.ACCESS_DENIED
      429 -> ErrorCodes.RATE_LIMITED
      else -> ErrorCodes.UPSTREAM_FAILURE
    }

internal suspend inline fun <reified T> HttpResponse.bybitV5ResponseBody(): BybitV5Response<T> {
  val text = bodyAsText()
  val answer: BybitV5Response<T> =
      try {
        json.decodeFromString(text)
      } catch (e: SerializationException) {
        if (text.isBlank()) {
          throw bybitError(statusCode(), "Empty response body (status $status)", cause = e)
        }
        val empty =
            try {
              json.decodeFromString<BybitV5ResponseEmpty>(text)
            } catch (notBybit: SerializationException) {
              throw unreadable(text, e)
            }
        if (empty.retCode == 0) {
          throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "deserialization failed", cause = e)
        }
        BybitV5Response(
            retCode = empty.retCode,
            retMsg = empty.retMsg,
            result = null,
            retExtInfo = empty.retExtInfo,
            time = empty.time)
      }
  val error = bybitRetCodeError(answer.retCode, answer.retMsg)?.error
  // Bybit failed while it handled the request. An unknown code is therefore not a refusal, because
  // the action may have happened.
  if (status.value >= 500 && error?.code == ErrorCodes.REJECTED)
      throw bybitError(ErrorCodes.UPSTREAM_FAILURE, error.message, answer.retCode, answer.retMsg)
  if (error?.code == ErrorCodes.RATE_LIMITED)
      throw bybitError(
          error.code,
          error.message,
          answer.retCode,
          answer.retMsg,
          retryAfter = limitResetsIn(answer.time))
  return answer
}

/**
 * How long until the rate limit that a request hit is reset. Bybit gives the reset time in a
 * header, and [answeredAt], its own clock, in the answer. Null if either is missing, or if the
 * reset time has passed. The header covers only the account's limit, so a reset time in the past
 * means that another limit was hit.
 */
@PublishedApi
internal fun HttpResponse.limitResetsIn(answeredAt: Long?): Duration? {
  val resetsAt = headers["X-Bapi-Limit-Reset-Timestamp"]?.toLongOrNull() ?: return null
  return answeredAt?.let { resetsAt - it }?.takeIf { it > 0 }?.milliseconds
}

/** Bybit's message to an IP address that it has blocked for sending requests too often. */
private const val TOO_FREQUENT = "access too frequent"

/**
 * How long Bybit asks a blocked address to wait:
 * https://bybit-exchange.github.io/docs/v5/rate-limit
 */
private val TOO_FREQUENT_WAIT = 10.minutes

/** The error for an answer that is not in Bybit's format. [text] is its body. */
@PublishedApi
internal fun HttpResponse.unreadable(text: String, cause: Exception): ExecutionHostException =
    if (status.value == 403 && text.contains(TOO_FREQUENT, ignoreCase = true))
        bybitError(
            ErrorCodes.RATE_LIMITED,
            "Bybit has stopped answering this IP address for sending too many requests",
            retMsg = text.trim(),
            cause = cause,
            retryAfter = TOO_FREQUENT_WAIT)
    else
        bybitError(
            statusCode(), "The response is not in Bybit's format (status $status)", cause = cause)
