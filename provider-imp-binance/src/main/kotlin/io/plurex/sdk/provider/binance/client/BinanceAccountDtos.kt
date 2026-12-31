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
 * What Binance answers an account's calls with, on its three APIs. One class reads an answer of
 * each API where they differ only in the fields one of them leaves out.
 */

/**
 * An order as it is read, listed and answered when placed or cancelled. Spot says what has traded
 * in the quote asset ([cummulativeQuoteQty]) and a futures API the average price ([avgPrice]); an
 * answer to placing or cancelling has the time of the change ([transactTime], [updateTime]) and not
 * the time the order was made ([time]).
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
 * An order of a futures API's algo service, which waits there for its trigger. When the trigger is
 * reached the service places an order in the matching engine, and [actualOrderId] is that order's
 * number. What it traded is that order's to say: Binance also answers with an `actualQty` here,
 * which it gives for an order whose trigger was never reached too, so it is not read.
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
  /** The number of the order it became, or null while its trigger has not been reached. */
  val becameOrderId: Long?
    get() = actualOrderId?.toLongOrNull()?.takeIf { it > 0 }
}

object BinanceAlgoStatus {
  const val NEW = "NEW"

  /** The trigger is reached, and the order is on its way to the matching engine. */
  const val TRIGGERING = "TRIGGERING"

  /** The order it became is in the matching engine. */
  const val TRIGGERED = "TRIGGERED"

  /** The order it became was filled or cancelled in the matching engine. */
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

  /** The conditional types of a futures API, which it takes only through its algo service. */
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

  /** Good till crossing: a futures order that is cancelled if it would take, which is post only. */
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
 * One trade of an account. Spot says which side the account was with [isBuyer] and [isMaker], and a
 * futures API with [buyer] and [maker], and it adds what the trade realized.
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
 * A futures account. The totals are those of the account as one, which USDⓈ-M states in USD for an
 * account that margins its assets together, and COIN-M does not state.
 */
@Serializable
data class BinanceFuturesAccount(
    val totalInitialMargin: BigDecimal? = null,
    val totalMaintMargin: BigDecimal? = null,
    val totalMarginBalance: BigDecimal? = null,
    val availableBalance: BigDecimal? = null,
    val assets: List<BinanceFuturesAsset> = emptyList(),
)

/** Whether a USDⓈ-M account margins its assets together. */
@Serializable data class BinanceMultiAssetsMargin(val multiAssetsMargin: Boolean)

/** One asset of a futures account, with the margin its positions and orders hold of it. */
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
 * One side of an account's position in a symbol. [positionAmt] is signed: under zero is short.
 * COIN-M says the leverage with it; USDⓈ-M says it in the symbol's configuration.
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

/** A futures symbol's leverage brackets: the larger the position, the lower the leverage. */
@Serializable
data class BinanceLeverageBrackets(
    val symbol: String,
    val brackets: List<BinanceLeverageBracket> = emptyList(),
)

/** One bracket, with the highest leverage a position in it can have. */
@Serializable
data class BinanceLeverageBracket(
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val initialLeverage: BigDecimal? = null,
)

/** The answer to setting a symbol's leverage. */
@Serializable
data class BinanceLeverage(
    val symbol: String? = null,
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val leverage: BigDecimal? = null,
)

@Serializable data class BinancePositionMode(val dualSidePosition: Boolean)

/**
 * One row of a futures account's income history. [tranId] is the row's own within its [incomeType],
 * and [tradeId] the trade of a row that came of one.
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

/** Spot's report of one change to an order, as its user data stream pushes it. */
@Serializable
data class BinanceExecutionReport(
    @SerialName("s") val symbol: String,
    /** The ID this request was made with: the cancel's own when the report is of a cancel. */
    @SerialName("c") val clientOrderId: String? = null,
    /** The ID the order was placed with, on the report of its cancel. */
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

/** A futures API's report of one change to an order, inside its `ORDER_TRADE_UPDATE` event. */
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
     * The algo order this order was until its trigger was reached, and 0 for an order that was
     * none. Binance's documents do not explain the field; Demo Trading fills it on USDⓈ-M and
     * COIN-M.
     */
    @SerialName("si") val algoId: Long? = null,
)

/** A futures API's report of a change to an algo order, inside its `ALGO_UPDATE` event. */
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
    /** Why the matching engine did not take the order it was to become. */
    @SerialName("rm") val failure: String? = null,
)

/** A value Binance sends as a string on one API and as a number on another; blank is null. */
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
