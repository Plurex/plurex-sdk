@file:UseSerializers(BigDecimalSerializer::class)

package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.provider.lib.json.BigDecimalSerializer
import io.plurex.sdk.provider.lib.json.FlexibleNullableBigDecimalSerializer
import java.math.BigDecimal
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/*
 * Binance's responses to account calls on its three APIs. Where the responses of the APIs differ
 * only in which fields they leave out, one class reads all of them.
 */

/**
 * An order, as Binance returns it when the order is read, listed, placed or cancelled. Spot sends
 * the total traded in the quote asset ([cummulativeQuoteQty]), and the futures APIs send the
 * average price ([avgPrice]). A response to placing or cancelling has the time of that change
 * ([transactTime] or [updateTime]), but not the time the order was created ([time]).
 */
@Serializable
data class BinanceOrder(
    val symbol: String,
    val orderId: Long,
    val clientOrderId: String? = null,
    val price: BigDecimal? = null,
    val origQty: BigDecimal? = null,
    val executedQty: BigDecimal? = null,
    val cummulativeQuoteQty: BigDecimal? = null,
    val origQuoteOrderQty: BigDecimal? = null,
    val avgPrice: BigDecimal? = null,
    val status: String,
    val timeInForce: String? = null,
    val type: String,
    val origType: String? = null,
    val side: String,
    val stopPrice: BigDecimal? = null,
    val workingType: String? = null,
    val reduceOnly: Boolean? = null,
    val positionSide: String? = null,
    val time: Long? = null,
    val transactTime: Long? = null,
    val updateTime: Long? = null,
)

/**
 * An order held by a futures API's algo service until its trigger is reached. The service then
 * places an order in the matching engine, and [actualOrderId] is the ID of that order. The traded
 * size must be read from that order. Binance also sends an `actualQty` here, but it is not used,
 * because Binance sends it even for an order whose trigger was never reached.
 */
@Serializable
data class BinanceAlgoOrder(
    val algoId: Long,
    val clientAlgoId: String? = null,
    val orderType: String,
    val symbol: String,
    val side: String,
    val positionSide: String? = null,
    val timeInForce: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val quantity: BigDecimal? = null,
    val algoStatus: String,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val triggerPrice: BigDecimal? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class) val price: BigDecimal? = null,
    val workingType: String? = null,
    val reduceOnly: Boolean? = null,
    val closePosition: Boolean? = null,
    val createTime: Long? = null,
    val updateTime: Long? = null,
    @Serializable(with = FlexibleStringSerializer::class) val actualOrderId: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val actualPrice: BigDecimal? = null,
) {
  /** The ID of the order in the matching engine, or null if the trigger has not been reached. */
  val becameOrderId: Long?
    get() = actualOrderId?.toLongOrNull()?.takeIf { it > 0 }
}

object BinanceAlgoStatus {
  const val NEW = "NEW"

  /** The trigger has been reached, and the order is on its way to the matching engine. */
  const val TRIGGERING = "TRIGGERING"

  /** The resulting order is in the matching engine. */
  const val TRIGGERED = "TRIGGERED"

  /** The resulting order was filled or cancelled in the matching engine. */
  const val FINISHED = "FINISHED"
  const val CANCELED = "CANCELED"
  const val REJECTED = "REJECTED"
  const val EXPIRED = "EXPIRED"
}

object BinanceWorkingType {
  const val MARK_PRICE = "MARK_PRICE"
  const val CONTRACT_PRICE = "CONTRACT_PRICE"
}

object BinanceOrderStatus {
  const val NEW = "NEW"
  const val PENDING_NEW = "PENDING_NEW"
  const val PARTIALLY_FILLED = "PARTIALLY_FILLED"
  const val FILLED = "FILLED"
  const val CANCELED = "CANCELED"
  const val PENDING_CANCEL = "PENDING_CANCEL"
  const val REJECTED = "REJECTED"
  const val EXPIRED = "EXPIRED"
  const val EXPIRED_IN_MATCH = "EXPIRED_IN_MATCH"
}

object BinanceOrderType {
  const val LIMIT = "LIMIT"
  const val LIMIT_MAKER = "LIMIT_MAKER"
  const val MARKET = "MARKET"
  const val STOP_LOSS = "STOP_LOSS"
  const val STOP_LOSS_LIMIT = "STOP_LOSS_LIMIT"
  const val TAKE_PROFIT = "TAKE_PROFIT"
  const val TAKE_PROFIT_LIMIT = "TAKE_PROFIT_LIMIT"

  /**
   * The conditional order types of the futures APIs, which accept them only through the algo
   * service.
   */
  const val STOP = "STOP"
  const val STOP_MARKET = "STOP_MARKET"
  const val TAKE_PROFIT_MARKET = "TAKE_PROFIT_MARKET"
  const val TRAILING_STOP_MARKET = "TRAILING_STOP_MARKET"
  const val LIQUIDATION = "LIQUIDATION"
}

object BinanceTimeInForce {
  const val GTC = "GTC"
  const val IOC = "IOC"
  const val FOK = "FOK"

  /** Good till crossing. This is post only on futures: the order is cancelled if it would take. */
  const val GTX = "GTX"
}

object BinancePositionSide {
  const val BOTH = "BOTH"
  const val LONG = "LONG"
  const val SHORT = "SHORT"
}

object BinanceSide {
  const val BUY = "BUY"
  const val SELL = "SELL"
}

/**
 * One trade of an account. Spot uses [isBuyer] and [isMaker] to describe the account's side of the
 * trade. The futures APIs use [buyer] and [maker], and also send the realized profit or loss.
 */
@Serializable
data class BinanceAccountTrade(
    val symbol: String,
    val id: Long,
    val orderId: Long,
    val price: BigDecimal,
    val qty: BigDecimal,
    val commission: BigDecimal? = null,
    val commissionAsset: String? = null,
    val time: Long,
    val isBuyer: Boolean? = null,
    val isMaker: Boolean? = null,
    val buyer: Boolean? = null,
    val maker: Boolean? = null,
    val realizedPnl: BigDecimal? = null,
    val marginAsset: String? = null,
)

@Serializable data class BinanceSpotAccount(val balances: List<BinanceSpotBalance> = emptyList())

@Serializable
data class BinanceSpotBalance(val asset: String, val free: BigDecimal, val locked: BigDecimal)

/** One asset of a futures wallet. */
@Serializable
data class BinanceFuturesBalance(
    val asset: String,
    val balance: BigDecimal,
    val availableBalance: BigDecimal,
)

/**
 * A futures account. The totals are for the whole account. USDⓈ-M sends them in USD if the account
 * uses multi-assets margin. COIN-M does not send them.
 */
@Serializable
data class BinanceFuturesAccount(
    val totalInitialMargin: BigDecimal? = null,
    val totalMaintMargin: BigDecimal? = null,
    val totalMarginBalance: BigDecimal? = null,
    val availableBalance: BigDecimal? = null,
    val assets: List<BinanceFuturesAsset> = emptyList(),
)

/** Whether a USDⓈ-M account uses multi-assets margin, where all of its assets share one margin. */
@Serializable data class BinanceMultiAssetsMargin(val multiAssetsMargin: Boolean)

/** One asset of a futures account, with the margin that its positions and orders use. */
@Serializable
data class BinanceFuturesAsset(
    val asset: String,
    val walletBalance: BigDecimal,
    val unrealizedProfit: BigDecimal,
    val marginBalance: BigDecimal,
    val maintMargin: BigDecimal,
    val initialMargin: BigDecimal,
    val availableBalance: BigDecimal,
)

/**
 * One side of an account's position in a symbol. [positionAmt] is negative for a short position.
 * COIN-M includes the leverage here, but USDⓈ-M returns it in the symbol's configuration.
 */
@Serializable
data class BinancePositionRisk(
    val symbol: String,
    val positionSide: String = BinancePositionSide.BOTH,
    val positionAmt: BigDecimal,
    val entryPrice: BigDecimal? = null,
    val markPrice: BigDecimal? = null,
    val unRealizedProfit: BigDecimal? = null,
    val liquidationPrice: BigDecimal? = null,
    val marginAsset: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val leverage: BigDecimal? = null,
)

/** An account's settings in a USDⓈ-M symbol. */
@Serializable
data class BinanceSymbolConfig(
    val symbol: String,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val leverage: BigDecimal? = null,
)

/** The leverage brackets of a futures symbol. A larger position has a lower maximum leverage. */
@Serializable
data class BinanceLeverageBrackets(
    val symbol: String,
    val brackets: List<BinanceLeverageBracket> = emptyList(),
)

/** One leverage bracket, with the highest leverage allowed for a position in it. */
@Serializable
data class BinanceLeverageBracket(
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val initialLeverage: BigDecimal? = null,
)

/** The response to a request to set a symbol's leverage. */
@Serializable
data class BinanceLeverage(
    val symbol: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val leverage: BigDecimal? = null,
)

@Serializable data class BinancePositionMode(val dualSidePosition: Boolean)

/**
 * One row of a futures account's income history. [tranId] is unique only within its [incomeType].
 * [tradeId] is set if the row came from a trade.
 */
@Serializable
data class BinanceIncome(
    val symbol: String? = null,
    val incomeType: String,
    val income: BigDecimal,
    val asset: String,
    val info: String? = null,
    val time: Long,
    @Serializable(with = FlexibleStringSerializer::class) val tranId: String? = null,
    @Serializable(with = FlexibleStringSerializer::class) val tradeId: String? = null,
)

@Serializable data class BinanceListenKey(val listenKey: String)

/** Spot's report of one change to an order, pushed on the user data stream. */
@Serializable
data class BinanceExecutionReport(
    @SerialName("s") val symbol: String,
    /**
     * The client order ID of the request that caused this report. For a cancel, it is the ID of the
     * cancel request.
     */
    @SerialName("c") val clientOrderId: String? = null,
    /**
     * The client order ID that the order was placed with. It is sent in the report of a cancel.
     */
    @SerialName("C") val originalClientOrderId: String? = null,
    @SerialName("S") val side: String,
    @SerialName("o") val type: String,
    @SerialName("f") val timeInForce: String? = null,
    @SerialName("q") val quantity: BigDecimal? = null,
    @SerialName("p") val price: BigDecimal? = null,
    @SerialName("P") val stopPrice: BigDecimal? = null,
    @SerialName("Q") val quoteOrderQty: BigDecimal? = null,
    @SerialName("x") val executionType: String,
    @SerialName("X") val status: String,
    @SerialName("r") val rejectReason: String? = null,
    @SerialName("i") val orderId: Long,
    @SerialName("z") val executedQty: BigDecimal? = null,
    @SerialName("Z") val cumulativeQuoteQty: BigDecimal? = null,
    @SerialName("O") val createdAt: Long? = null,
    @SerialName("T") val transactTime: Long? = null,
)

/** A futures API's report of one change to an order, sent in an `ORDER_TRADE_UPDATE` event. */
@Serializable
data class BinanceOrderTradeUpdate(
    @SerialName("s") val symbol: String,
    @SerialName("c") val clientOrderId: String? = null,
    @SerialName("S") val side: String,
    @SerialName("o") val type: String,
    @SerialName("ot") val originalType: String? = null,
    @SerialName("f") val timeInForce: String? = null,
    @SerialName("q") val quantity: BigDecimal? = null,
    @SerialName("p") val price: BigDecimal? = null,
    @SerialName("ap") val averagePrice: BigDecimal? = null,
    @SerialName("sp") val stopPrice: BigDecimal? = null,
    @SerialName("wt") val workingType: String? = null,
    @SerialName("x") val executionType: String,
    @SerialName("X") val status: String,
    @SerialName("i") val orderId: Long,
    @SerialName("z") val executedQty: BigDecimal? = null,
    @SerialName("T") val tradeTime: Long? = null,
    @SerialName("R") val reduceOnly: Boolean? = null,
    @SerialName("ps") val positionSide: String? = null,
    /**
     * The ID of the algo order that this order came from, or 0 if it did not come from one.
     * Binance's documentation does not explain this field, but Demo Trading sends it on both USDⓈ-M
     * and COIN-M.
     */
    @SerialName("si") val algoId: Long? = null,
)

/** A futures API's report of a change to an algo order, sent in an `ALGO_UPDATE` event. */
@Serializable
data class BinanceAlgoUpdate(
    @SerialName("aid") val algoId: Long,
    @SerialName("caid") val clientAlgoId: String? = null,
    @SerialName("o") val orderType: String,
    @SerialName("s") val symbol: String,
    @SerialName("S") val side: String,
    @SerialName("ps") val positionSide: String? = null,
    @SerialName("f") val timeInForce: String? = null,
    @SerialName("q")
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val quantity: BigDecimal? = null,
    @SerialName("X") val algoStatus: String,
    @SerialName("tp")
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val triggerPrice: BigDecimal? = null,
    @SerialName("p")
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val price: BigDecimal? = null,
    @SerialName("wt") val workingType: String? = null,
    @SerialName("R") val reduceOnly: Boolean? = null,
    @SerialName("cp") val closePosition: Boolean? = null,
    @SerialName("ai")
    @Serializable(with = FlexibleStringSerializer::class)
    val actualOrderId: String? = null,
    @SerialName("ap")
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val averagePrice: BigDecimal? = null,
    @SerialName("aq")
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val executedQty: BigDecimal? = null,
    /** Why the matching engine refused the order after its trigger was reached. */
    @SerialName("rm") val failure: String? = null,
)

/** A value that Binance sends as a string on one API and as a number on another. Blank is null. */
internal object FlexibleStringSerializer : KSerializer<String?> {
  override val descriptor = PrimitiveSerialDescriptor("BinanceFlexibleString", PrimitiveKind.STRING)

  override fun deserialize(decoder: Decoder): String? {
    val element =
        (decoder as? JsonDecoder)?.decodeJsonElement()
            ?: return decoder.decodeString().takeIf { it.isNotBlank() }
    return (element as? JsonPrimitive)
        ?.takeIf { it !is JsonNull }
        ?.content
        ?.takeIf { it.isNotBlank() }
  }

  override fun serialize(encoder: Encoder, value: String?) {
    if (value == null) encoder.encodeNull() else encoder.encodeString(value)
  }
}
