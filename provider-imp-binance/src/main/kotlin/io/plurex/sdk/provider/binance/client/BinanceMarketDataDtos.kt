@file:UseSerializers(BigDecimalSerializer::class)

package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.provider.lib.json.BigDecimalEmptyStringSerializer
import io.plurex.sdk.provider.lib.json.BigDecimalSerializer
import io.plurex.sdk.provider.lib.json.FlexibleNullableBigDecimalSerializer
import java.math.BigDecimal
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/*
 * Binance's public market data as it sends it. One class reads an answer of all three products
 * where they differ only in the fields they carry, and a field a product does not send is null.
 */

@Serializable data class BinanceExchangeInfo(val symbols: List<BinanceSymbol> = emptyList())

/**
 * One symbol of a product's exchange information. Spot says [status]; USDⓈ-M says [status] and what
 * kind of contract it is; COIN-M says [contractStatus] and the size of a contract.
 */
@Serializable
data class BinanceSymbol(
    val symbol: String,
    val pair: String? = null,
    val status: String? = null,
    val contractStatus: String? = null,
    val contractType: String? = null,
    /** What a futures symbol is a contract on, in Binance's word: a coin, a share and so on. */
    val underlyingType: String? = null,
    val deliveryDate: Long? = null,
    val baseAsset: String,
    val quoteAsset: String,
    val marginAsset: String? = null,
    /** A number where every other decimal of Binance's is a string. */
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val contractSize: BigDecimal? = null,
    val orderTypes: List<String> = emptyList(),
    val timeInForce: List<String> = emptyList(),
    /** How many decimals spot takes of the quote asset, as in a market order sized in it. */
    val quoteAssetPrecision: Int? = null,
    val quoteOrderQtyMarketAllowed: Boolean? = null,
    val isSpotTradingAllowed: Boolean? = null,
    val filters: List<BinanceFilter> = emptyList(),
) {
  /** The symbol's status in Binance's own word, whichever field its product puts it in. */
  val state: String?
    get() = status ?: contractStatus

  fun filter(type: String): BinanceFilter? = filters.firstOrNull { it.filterType == type }
}

/** One filter of a symbol, with the fields of whichever [filterType] it is. */
@Serializable
data class BinanceFilter(
    val filterType: String,
    val tickSize: BigDecimal? = null,
    val stepSize: BigDecimal? = null,
    val minQty: BigDecimal? = null,
    /** The least value of an order: spot's `NOTIONAL` and `MIN_NOTIONAL` filters name it so. */
    val minNotional: BigDecimal? = null,
    /** The least value of an order as USDⓈ-M's `MIN_NOTIONAL` filter names it. */
    val notional: BigDecimal? = null,
    val applyMinToMarket: Boolean? = null,
    val applyToMarket: Boolean? = null,
)

object BinanceFilterType {
  const val PRICE_FILTER = "PRICE_FILTER"
  const val LOT_SIZE = "LOT_SIZE"
  const val MARKET_LOT_SIZE = "MARKET_LOT_SIZE"
  const val NOTIONAL = "NOTIONAL"
  const val MIN_NOTIONAL = "MIN_NOTIONAL"
}

object BinanceSymbolStatus {
  const val TRADING = "TRADING"
  const val PRE_DELIVERING = "PRE_DELIVERING"
  const val DELIVERING = "DELIVERING"
  const val DELIVERED = "DELIVERED"
  const val PRE_SETTLE = "PRE_SETTLE"
  const val SETTLING = "SETTLING"
  const val CLOSE = "CLOSE"

  /** Spot's words for a pair it takes no order on. */
  const val END_OF_DAY = "END_OF_DAY"
  const val HALT = "HALT"
  const val BREAK = "BREAK"
}

object BinanceContractType {
  const val PERPETUAL = "PERPETUAL"

  /** A perpetual of an equity, a commodity or a market not yet listed, on USDⓈ-M. */
  const val TRADIFI_PERPETUAL = "TRADIFI_PERPETUAL"

  /** A perpetual Binance is closing down, whose positions it settles. */
  const val PERPETUAL_DELIVERING = "PERPETUAL_DELIVERING"
  const val CURRENT_MONTH = "CURRENT_MONTH"
  const val NEXT_MONTH = "NEXT_MONTH"
  const val CURRENT_QUARTER = "CURRENT_QUARTER"
  const val NEXT_QUARTER = "NEXT_QUARTER"

  val PERPETUALS = setOf(PERPETUAL, TRADIFI_PERPETUAL, PERPETUAL_DELIVERING)
  val DATED = setOf(CURRENT_MONTH, NEXT_MONTH, CURRENT_QUARTER, NEXT_QUARTER)
}

/** How one USDⓈ-M perpetual is funded, where Binance has set it apart from its default. */
@Serializable
data class BinanceFundingInfo(
    val symbol: String,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val adjustedFundingRateCap: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val adjustedFundingRateFloor: BigDecimal? = null,
    val fundingIntervalHours: Int? = null,
)

/**
 * A book read to some depth. [lastUpdateId] is the number of the last change in it, which the
 * changes of the depth stream are numbered by. A futures product says when the book was sent, [E],
 * and when the matching engine made it, [T]; spot says neither.
 */
@Serializable
data class BinanceDepth(
    val lastUpdateId: Long,
    @SerialName("E") val eventTime: Long? = null,
    @SerialName("T") val transactionTime: Long? = null,
    val bids: List<List<BigDecimal>> = emptyList(),
    val asks: List<List<BigDecimal>> = emptyList(),
)

/** The best bid and ask of a futures symbol, with the number of the change that made it. */
@Serializable
data class BinanceBookTicker(
    val symbol: String,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val bidPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val bidQty: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val askPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val askQty: BigDecimal? = null,
    val time: Long? = null,
    val lastUpdateId: Long? = null,
)

/**
 * The best bid and ask of a symbol as either read gives it: a side with no order is null.
 * [updateId] numbers the change that made it, as the best bid and ask stream numbers its own.
 */
data class BinanceTop(
    val bid: Pair<BigDecimal, BigDecimal>?,
    val ask: Pair<BigDecimal, BigDecimal>?,
    val updateId: Long?,
    val time: Long?,
)

/** One of spot's recent trades. */
@Serializable
data class BinanceSpotTrade(
    val id: Long,
    val price: BigDecimal,
    val qty: BigDecimal,
    val time: Long,
    val isBuyerMaker: Boolean,
)

/**
 * One aggregate trade: the fills of one taker order at one price, which is what a futures product
 * streams as a trade. [id] is the aggregate's own number.
 */
@Serializable
data class BinanceAggTrade(
    @SerialName("a") val id: Long,
    @SerialName("p") val price: BigDecimal,
    @SerialName("q") val qty: BigDecimal,
    @SerialName("T") val time: Long,
    @SerialName("m") val isBuyerMaker: Boolean,
)

/** A trade as the venue reads it, whichever product it is of. */
data class BinancePublicTrade(
    val id: Long,
    val price: BigDecimal,
    val qty: BigDecimal,
    val time: Long,
    val isBuyerMaker: Boolean,
)

/**
 * The statistics of a symbol over the last 24 hours. [volume] is in the base asset on spot and
 * USDⓈ-M, which give [quoteVolume] beside it, and in contracts on COIN-M, which gives [baseVolume].
 * Binance answers for a symbol it has stopped serving with no field at all.
 */
@Serializable
data class BinanceTicker(
    val symbol: String? = null,
    val lastPrice: BigDecimal? = null,
    val openPrice: BigDecimal? = null,
    val highPrice: BigDecimal? = null,
    val lowPrice: BigDecimal? = null,
    val prevClosePrice: BigDecimal? = null,
    val volume: BigDecimal? = null,
    val quoteVolume: BigDecimal? = null,
    val baseVolume: BigDecimal? = null,
    val closeTime: Long? = null,
)

/** The price a symbol last traded at. */
@Serializable data class BinancePrice(val symbol: String, val price: BigDecimal)

/**
 * A symbol's last price and how far it moved over the last 24 hours. [priceChangePercent] is in
 * percent, so `-1.5` is a fall of one and a half percent.
 */
@Serializable
data class BinanceDayTicker(
    val symbol: String,
    val lastPrice: BigDecimal,
    val priceChangePercent: BigDecimal? = null,
)

/**
 * The mark and index price of a futures symbol and the funding indicated for it. A dated contract
 * has a next funding time of zero, and a rate that is zero or blank.
 */
@Serializable
data class BinancePremiumIndex(
    val symbol: String,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val markPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val indexPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val lastFundingRate: BigDecimal? = null,
    val nextFundingTime: Long? = null,
    val time: Long? = null,
)

/** A futures symbol's open interest, in contracts. */
@Serializable
data class BinanceOpenInterest(
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val openInterest: BigDecimal? = null,
    val time: Long? = null,
)

/**
 * One candle, from its row. [volume] is the row's sixth value and [otherVolume] its eighth: the
 * base and the quote asset's on spot and USDⓈ-M, contracts and the base asset's on COIN-M, and both
 * zero on a candle of the mark or the index price.
 */
data class BinanceKline(
    val openTime: Long,
    val open: BigDecimal,
    val high: BigDecimal,
    val low: BigDecimal,
    val close: BigDecimal,
    val volume: BigDecimal?,
    val otherVolume: BigDecimal?,
)

/** The candles Binance keeps of a market: of its trades, of its mark price and of its index. */
enum class BinanceKlineSeries(internal val path: String) {
  TRADED("klines"),
  MARK("markPriceKlines"),
  /** Asked for by pair, not by symbol: the index is of the pair. */
  INDEX("indexPriceKlines"),
}

/** One funding of a perpetual: when, at what rate, and the mark price it was charged on. */
@Serializable
data class BinanceFundingRate(
    val symbol: String,
    val fundingTime: Long,
    val fundingRate: BigDecimal,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val markPrice: BigDecimal? = null,
)
