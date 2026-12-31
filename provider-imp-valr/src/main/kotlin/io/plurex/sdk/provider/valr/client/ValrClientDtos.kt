@file:UseSerializers(BigDecimalSerializer::class, BigDecimalEmptyStringSerializer::class)

package io.plurex.sdk.provider.valr.client

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.provider.lib.http.retryAfter
import io.plurex.sdk.provider.lib.http.upstream
import io.plurex.sdk.provider.lib.json.*
import java.math.BigDecimal
import kotlin.time.Duration
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

@Serializable
data class ValrCurrencyPair(
    val symbol: String,
    val baseCurrency: String,
    val quoteCurrency: String,
    val active: Boolean,
    val minBaseAmount: BigDecimal,
    val maxBaseAmount: BigDecimal,
    val minQuoteAmount: BigDecimal,
    val maxQuoteAmount: BigDecimal,
    val tickSize: BigDecimal,
    val baseDecimalPlaces: Int,
    val currencyPairType: String,
    val marginTradingAllowed: Boolean,
    val initialMarginFraction: Double? = null
)

object ValrCurrencyPairTypes {
  const val SPOT = "SPOT"
  const val FUTURE = "FUTURE"
}

@Serializable
enum class ValrTimeInForce {
  GTC, // Good till cancelled
  IOC, // Immediate or cancel
  FOK // Fill or kill
}

@Serializable
enum class ValrStopType {
  TAKE_PROFIT_LIMIT,
  STOP_LOSS_LIMIT
}

@Serializable
data class ValrLimitOrderNew(
    val side: ValrMarketSide,
    val quantity: BigDecimal,
    val price: BigDecimal,
    val pair: String,
    val postOnly: Boolean = false,
    val customerOrderId: String? = null,
    val timeInForce: ValrTimeInForce? = null,
    val reduceOnly: Boolean? = null,
    val allowMargin: Boolean? = null
)

@Serializable
data class ValrStopLimitOrderNew(
    val side: ValrMarketSide,
    val quantity: BigDecimal,
    val price: BigDecimal,
    val stopPrice: BigDecimal,
    val pair: String,
    val type: ValrStopType,
    val postOnly: Boolean? = null,
    val customerOrderId: String? = null,
    val timeInForce: ValrTimeInForce? = null,
    val reduceOnly: Boolean? = null,
    val allowMargin: Boolean? = null
)

@Serializable
data class ValrMarketOrderNew(
    val pair: String,
    val side: ValrMarketSide,
    val baseAmount: BigDecimal? = null,
    val quoteAmount: BigDecimal? = null,
    val customerOrderId: String? = null,
    val timeInForce: ValrTimeInForce? = null,
    val reduceOnly: Boolean? = null,
    val allowMargin: Boolean? = null
)

@Serializable
data class ValrOrderRequest(
    val pair: String,
    val orderId: String? = null,
    val customerOrderId: String? = null
)

@Serializable
data class ValrCancelledOrder(val orderId: String? = null, val customerOrderId: String? = null)

@Serializable
data class ValrOrderCreatedResponse(val id: String? = null, val orderId: String? = null) {
  val anyId: String
    get() =
        id
            ?: orderId
            ?: throw valrError(
                ErrorCodes.UPSTREAM_FAILURE, "VALR returned no ID when the order was placed")
}

@Serializable
data class ValrOpenOrder(
    val orderId: String,
    val customerOrderId: String? = null,
    val side: String,
    val type: String,
    val price: BigDecimal,
    val stopPrice: BigDecimal? = null,
    val currencyPair: String,
    val createdAt: String,
    val updatedAt: String? = null,
    val status: String,
    val quantity: BigDecimal? = null,
    val originalQuantity: BigDecimal? = null,
    val remainingQuantity: BigDecimal? = null,
    val filledPercentage: String? = null
)

@Serializable
data class ValrOpenConditionalOrder(
    val orderId: String,
    val triggerOrderSide: String,
    val triggerOrderType: String,
    val currencyPair: String,
    val createdAt: String,
    val updatedAt: String,
    val triggerType: String,
    val conditionalType: String,
    val customerOrderId: String? = null,
    val positionSide: String? = null,
    val positionId: String? = null,
    val quantity: BigDecimal,
    val takeProfitTriggerPrice: BigDecimal? = null,
    val takeProfitPlacePrice: BigDecimal? = null,
    val stopLossTriggerPrice: BigDecimal? = null,
    val stopLossPlacePrice: BigDecimal? = null,
    val linkedOrderId: String? = null,
    val allowMargin: Boolean? = null
)

@Serializable
data class ValrHistoryOrder(
    val orderId: String,
    val customerOrderId: String? = null,
    val orderStatusType: String = "",
    val currencyPair: String,
    val averagePrice: BigDecimal,
    val originalPrice: BigDecimal,
    val remainingQuantity: BigDecimal,
    val originalQuantity: BigDecimal,
    val total: BigDecimal,
    val totalFee: BigDecimal,
    val feeCurrency: String,
    val orderSide: String,
    val orderType: String,
    val failedReason: String? = null,
    val orderCreatedAt: String,
    val orderUpdatedAt: String? = null,
    val stopPrice: BigDecimal? = null
)

@Serializable
data class ValrStatusOrder(
    val orderId: String,
    val customerOrderId: String? = null,
    val orderStatusType: String,
    val currencyPair: String,
    val originalPrice: BigDecimal,
    val remainingQuantity: BigDecimal,
    val originalQuantity: BigDecimal,
    val orderSide: String,
    val orderType: String,
    val failedReason: String? = null,
    val orderCreatedAt: String,
    val orderUpdatedAt: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val stopPrice: BigDecimal? = null,
)

@Serializable
data class ValrAccountTrade(
    val price: BigDecimal,
    val quantity: BigDecimal,
    val currencyPair: String,
    val tradedAt: String,
    val takerSide: String? = null,
    val side: String? = null,
    val orderId: String,
    val id: String,
    val sequenceId: Long? = null,
    val fee: BigDecimal,
    val feeCurrency: String
)

@Serializable
data class ValrAccount(
    @Serializable(with = ValrCurrencySerializer::class) val currency: String,
    val available: BigDecimal,
    val reserved: BigDecimal,
    val total: BigDecimal
)

/**
 * A currency, which VALR sends either as its code or as an object. The `shortName` of the object is
 * the code (`ZAR`). Its `symbol` can be the currency sign (`R`).
 */
object ValrCurrencySerializer : KSerializer<String> {
  override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("ValrCurrency", PrimitiveKind.STRING)

  override fun deserialize(decoder: Decoder): String {
    val input = decoder as? JsonDecoder ?: return decoder.decodeString()
    return when (val element = input.decodeJsonElement()) {
      is JsonPrimitive -> element.content
      is JsonObject ->
          element["shortName"]?.jsonPrimitive?.content
              ?: element["symbol"]?.jsonPrimitive?.content
              ?: throw SerializationException("Missing symbol in currency object: $element")
      else -> throw SerializationException("Unexpected JSON element for currency: $element")
    }
  }

  override fun serialize(encoder: Encoder, value: String) {
    encoder.encodeString(value)
  }
}

@Serializable
enum class ValrMarketSide {
  BUY,
  SELL;

  fun toOrderSide(): OrderSide {
    return when (this) {
      BUY -> OrderSide.BUY
      SELL -> OrderSide.SELL
    }
  }

  companion object {
    fun fromString(value: String): ValrMarketSide {
      return ValrMarketSide.valueOf(value.uppercase())
    }
  }
}

fun OrderSide.toValrSide(): ValrMarketSide {
  return when (this) {
    OrderSide.SELL -> ValrMarketSide.SELL
    OrderSide.BUY -> ValrMarketSide.BUY
  }
}

object ValrStatusTypes {
  const val PLACED = "Placed"
  const val ACTIVE = "Active"
  const val PARTIALLY_FILLED = "Partially Filled"
  const val FILLED = "Filled"
  const val FAILED = "Failed"
  const val CANCELLED = "Cancelled"
  const val EXPIRED = "Expired"
  const val PARTIALLY_FILLED_DUE_TO_SLIPPAGE = "Partially Filled Due To Slippage"
  const val ORDER_MODIFIED = "Order Modified"
  const val REPRICED_DUE_TO_SLIPPAGE = "Repriced Due To Slippage"
  const val PARTIALLY_FILLED_AND_CANCELLED_DUE_TO_SLIPPAGE =
      "Partially Filled and Cancelled Due To Slippage"
  const val ORDER_PRICE_MODIFIED_DUE_TO_SLIPPAGE_LIMITS =
      "Order price has been modified due to slippage limits"
  const val INSTANT_ORDER_BALANCE_RESERVE_FAILED = "Instant Order Balance Reserve Failed"
  const val INSTANT_ORDER_BALANCE_RESERVED = "Instant Order Balance Reserved"
  const val INSTANT_ORDER_COMPLETED = "Instant Order Completed"
}

object ValrOrderTypes {
  const val MARKET = "market"
  const val SIMPLE = "simple"
  const val SIMPLE_SWAP = "simple-swap"
  const val MARKET_REDUCE_ONLY = "market-reduce-only"
  const val LIMIT_REDUCE_ONLY = "limit-reduce-only"
  const val LIMIT = "limit"
  const val STOP_LOSS_LIMIT = "stop-loss-limit"
  const val TAKE_PROFIT_LIMIT = "take-profit-limit"
  const val LIMIT_POST_ONLY = "post-only limit"
}

@Serializable
data class ValrAccountMarginInformation(
    val referenceCurrency: String,
    val availableInReference: BigDecimal,
    val totalBorrowedInReference: BigDecimal,
    val collateralizedBalancesInReference: BigDecimal,
    val tradeReservedInReference: BigDecimal,
    val initialRequiredInReference: BigDecimal,
    val totalUnrealisedFuturesPnlInReference: BigDecimal,
    val totalPositionsAtEntryInReference: BigDecimal,
    val totalLeveragedExposureInReference: BigDecimal,
    val autoCloseMarginFraction: BigDecimal,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val marginFraction: BigDecimal? = null,
    val leverageMultiple: Double? = null
)

@Serializable
enum class ValrPositionSide {
  buy,
  sell
}

@Serializable
data class ValrPosition(
    val pair: String,
    val side: ValrPositionSide,
    val quantity: BigDecimal,
    val realisedPnl: BigDecimal,
    val totalSessionEntryQuantity: BigDecimal,
    val totalSessionValue: BigDecimal,
    val sessionAverageEntryPrice: BigDecimal,
    val averageEntryPrice: BigDecimal,
    val unrealisedPnl: BigDecimal,
    val positionId: String
)

@Serializable
data class ValrLoan(
    val loanId: String,
    val currency: String,
    val totalAmount: BigDecimal,
    val usedAmount: BigDecimal,
    val hourlyRate: BigDecimal,
    val createdAt: String,
    val updatedAt: String
)

@Serializable
data class ValrAccountMarginStatus(
    val marginEnabled: Boolean,
    val futuresEnabled: Boolean,
)

@Serializable
data class ValrMarketSummary(
    val currencyPair: String = "",
    val askPrice: BigDecimal? = null,
    val bidPrice: BigDecimal? = null,
    val lastTradedPrice: BigDecimal? = null,
    val previousClosePrice: BigDecimal? = null,
    val baseVolume: BigDecimal? = null,
    val quoteVolume: BigDecimal? = null,
    val highPrice: BigDecimal? = null,
    val lowPrice: BigDecimal? = null,
    val created: String? = null,
    val changeFromPrevious: BigDecimal? = null,
    val markPrice: BigDecimal? = null,
)

@Serializable data class ValrAccountLeverageInformation(val leverageMultiple: Double? = null)

@Serializable
data class ValrMarketOrderTypes(val currencyPair: String, val orderTypes: List<String>)

@Serializable data class ValrSetLeverageRequest(val leverageMultiple: Int)

@Serializable
data class ValrTransactionTypeInfo(
    val type: String,
    val description: String? = null,
)

object ValrTransactionTypeSerializer : KSerializer<ValrTransactionTypeInfo> {
  override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("ValrTransactionTypeInfo", PrimitiveKind.STRING)

  override fun deserialize(decoder: Decoder): ValrTransactionTypeInfo {
    val input =
        decoder as? JsonDecoder ?: return ValrTransactionTypeInfo(type = decoder.decodeString())
    return when (val element = input.decodeJsonElement()) {
      is JsonPrimitive -> ValrTransactionTypeInfo(type = element.content)
      is JsonObject -> {
        val type =
            element["type"]?.jsonPrimitive?.content ?: element["name"]?.jsonPrimitive?.content ?: ""
        val description = element["description"]?.jsonPrimitive?.content
        ValrTransactionTypeInfo(type = type, description = description)
      }
      else -> throw SerializationException("Unexpected JSON element for transaction type: $element")
    }
  }

  override fun serialize(encoder: Encoder, value: ValrTransactionTypeInfo) {
    encoder.encodeSerializableValue(ValrTransactionTypeInfo.serializer(), value)
  }
}

@Serializable
data class ValrTransactionAdditionalInfo(
    val currencyPairSymbol: String? = null,
    val currencyPair: String? = null,
    val orderId: String? = null,
    val positionId: String? = null,
    val transactionId: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val costPerCoin: BigDecimal? = null,
)

@Serializable
data class ValrTransactionRecord(
    val id: String,
    @Serializable(with = ValrTransactionTypeSerializer::class)
    val transactionType: ValrTransactionTypeInfo,
    @Serializable(with = ValrCurrencySerializer::class) val debitCurrency: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val debitValue: BigDecimal? = null,
    @Serializable(with = ValrCurrencySerializer::class) val creditCurrency: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val creditValue: BigDecimal? = null,
    @Serializable(with = ValrCurrencySerializer::class) val feeCurrency: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val feeValue: BigDecimal? = null,
    val eventAt: String,
    val additionalInfo: ValrTransactionAdditionalInfo? = null,
)

private const val INSUFFICIENT_BALANCE = "Insufficient Balance"

private const val NATIVE_DESCRIPTION_LIMIT = 500

/**
 * The error for a response with an unexpected status. VALR distinguishes its refusals by HTTP
 * status. [body] is `{"code": ..., "message": ...}`, with VALR's own code and message. [notFound]
 * is the error code for a 404, which is [ErrorCodes.ORDER_NOT_FOUND] for a call that names one
 * order. [retryAfter] is how long VALR asked to wait, if it did.
 */
internal fun valrStatusError(
    status: Int,
    body: String,
    notFound: String = ErrorCodes.NOT_FOUND,
    retryAfter: Duration? = null,
): ExecutionHostException {
  val refusal =
      try {
        json.parseToJsonElement(body) as? JsonObject
      } catch (_: SerializationException) {
        null
      }
  val nativeCode = (refusal?.get("code") as? JsonPrimitive)?.content
  val nativeDescription =
      (refusal?.get("message") as? JsonPrimitive)?.content
          ?: body.trim().take(NATIVE_DESCRIPTION_LIMIT).takeIf { it.isNotEmpty() }

  fun error(code: String, message: String) =
      valrError(code, "$message (status $status)", nativeCode, nativeDescription)
  return when (status) {
    429 ->
        valrError(
            ErrorCodes.RATE_LIMITED,
            "VALR rate limited the request (status $status)",
            nativeCode,
            nativeDescription,
            retryAfter = retryAfter)
    401 -> error(ErrorCodes.CREDENTIAL_REJECTED, "VALR rejected the credential")
    403 -> error(ErrorCodes.ACCESS_DENIED, "VALR denied access")
    404 -> error(notFound, "VALR did not find what was requested")
    400 ->
        // VALR has no separate code for this. Only the message shows it.
        if (INSUFFICIENT_BALANCE in body)
            error(ErrorCodes.INSUFFICIENT_FUNDS, "VALR found insufficient balance")
        else error(ErrorCodes.REJECTED, "VALR refused the request")
    else -> error(ErrorCodes.UPSTREAM_FAILURE, "Unexpected response from VALR")
  }
}

/**
 * A failure of the client, as an SDK error. [nativeCode] and [nativeDescription] are the ones VALR
 * answered with, if it did.
 */
internal fun valrError(
    code: String,
    message: String,
    nativeCode: String? = null,
    nativeDescription: String? = null,
    cause: Throwable? = null,
    retryAfter: Duration? = null,
    instruments: List<Instrument> = emptyList(),
): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(
            code = code,
            message = message,
            nativeCode = nativeCode,
            nativeDescription = nativeDescription,
            retryAfter = retryAfter,
            instruments = instruments),
        cause)

/** The name of the exchange in an error about failing to reach it. */
internal const val VALR = "VALR"

private val json = Json {
  ignoreUnknownKeys = true
  explicitNulls = false
}

/** The response's body if its status is [expected]. Any other status throws an error. */
internal suspend fun HttpResponse.valrChecked(
    expected: HttpStatusCode = HttpStatusCode.OK,
    notFound: String = ErrorCodes.NOT_FOUND,
): String {
  val text = upstream(VALR) { bodyAsText() }
  if (status != expected) throw valrStatusError(status.value, text, notFound, retryAfter())
  return text
}

/** The response's body as [T] if its status is [expected]. Any other status throws an error. */
internal suspend inline fun <reified T> HttpResponse.valrBody(
    expected: HttpStatusCode = HttpStatusCode.OK,
    notFound: String = ErrorCodes.NOT_FOUND,
): T {
  val text = valrChecked(expected, notFound)
  return try {
    json.decodeFromString(text)
  } catch (e: IllegalArgumentException) {
    // This is a SerializationException, or a field that cannot be parsed, such as a decimal.
    throw valrError(ErrorCodes.UPSTREAM_FAILURE, "deserialization failed", cause = e)
  }
}
