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
 * Binance's public market data in the form that Binance sends it. Where the responses of the three
 * products differ only in their fields, one class reads all of them. A field that a product does
 * not send is null.
 */

@Serializable data class BinanceExchangeInfo(val symbols: List<BinanceSymbol> = emptyList())

/**
 * One symbol in a product's exchange information. Spot sends [status]. USDⓈ-M sends [status] and
 * the contract type. COIN-M sends [contractStatus] and the contract size.
 */
@Serializable
data class BinanceSymbol(
    val symbol: String,
    val pair: String? = null,
    val status: String? = null,
    val contractStatus: String? = null,
    val contractType: String? = null,
    /**
     * Binance's name for the kind of underlying asset of a futures contract, such as a coin or an
     * equity.
     */
    val underlyingType: String? = null,
    val deliveryDate: Long? = null,
    val baseAsset: String,
    val quoteAsset: String,
    val marginAsset: String? = null,
    /** Binance sends this as a number, although it sends every other decimal as a string. */
    @Serializable(with = FlexibleNullableBigDecimalSerializer::class)
    val contractSize: BigDecimal? = null,
    val orderTypes: List<String> = emptyList(),
    val timeInForce: List<String> = emptyList(),
    /**
     * How many decimals spot accepts for amounts of the quote asset, such as the size of a market
     * order in the quote asset.
     */
    val quoteAssetPrecision: Int? = null,
    val quoteOrderQtyMarketAllowed: Boolean? = null,
    val isSpotTradingAllowed: Boolean? = null,
    val filters: List<BinanceFilter> = emptyList(),
) {
  /** The symbol's status as Binance names it, from whichever field its product uses. */
  val state: String?
    get() = status ?: contractStatus

  fun filter(type: String): BinanceFilter? = filters.firstOrNull { it.filterType == type }
}

/** One filter of a symbol. Which fields it has depends on its [filterType]. */
@Serializable
data class BinanceFilter(
    val filterType: String,
    val tickSize: BigDecimal? = null,
    val stepSize: BigDecimal? = null,
    val minQty: BigDecimal? = null,
    /** The minimum value of an order, as named in spot's `NOTIONAL` and `MIN_NOTIONAL` filters. */
    val minNotional: BigDecimal? = null,
    /** The minimum value of an order, as named in USDⓈ-M's `MIN_NOTIONAL` filter. */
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

  /** The statuses of a spot symbol that is not accepting orders. */
  const val END_OF_DAY = "END_OF_DAY"
  const val HALT = "HALT"
  const val BREAK = "BREAK"
}

object BinanceContractType {
  const val PERPETUAL = "PERPETUAL"

  /** A USDⓈ-M perpetual on an equity, a commodity or a market that is not yet listed. */
  const val TRADIFI_PERPETUAL = "TRADIFI_PERPETUAL"

  /** A perpetual that Binance is closing down. Binance settles its open positions. */
  const val PERPETUAL_DELIVERING = "PERPETUAL_DELIVERING"
  const val CURRENT_MONTH = "CURRENT_MONTH"
  const val NEXT_MONTH = "NEXT_MONTH"
  const val CURRENT_QUARTER = "CURRENT_QUARTER"
  const val NEXT_QUARTER = "NEXT_QUARTER"

  val PERPETUALS = setOf(PERPETUAL, TRADIFI_PERPETUAL, PERPETUAL_DELIVERING)
  val DATED = setOf(CURRENT_MONTH, NEXT_MONTH, CURRENT_QUARTER, NEXT_QUARTER)
}

/** The funding terms of one USDⓈ-M perpetual, sent only if they differ from Binance's default. */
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
 * An order book read to a given depth. [lastUpdateId] is the ID of the last update included in it,
 * from the same sequence as the update IDs of the depth stream. A futures product also sends
 * [eventTime], when the book was sent, and [transactionTime], when the matching engine produced it.
 * Spot sends neither.
 */
@Serializable
data class BinanceDepth(
    val lastUpdateId: Long,
    @SerialName("E") val eventTime: Long? = null,
    @SerialName("T") val transactionTime: Long? = null,
    val bids: List<List<BigDecimal>> = emptyList(),
    val asks: List<List<BigDecimal>> = emptyList(),
)

/** The best bid and ask of a futures symbol, with the ID of the update that produced it. */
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
 * The best bid and ask of a symbol, from either kind of read. A side with no orders is null.
 * [updateId] is the ID of the update that produced it, from the same sequence as the stream's.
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
 * One aggregate trade, which combines the fills of one taker order at one price. The futures
 * products stream these as their trades. [id] is the ID of the aggregate trade.
 */
@Serializable
data class BinanceAggTrade(
    @SerialName("a") val id: Long,
    @SerialName("p") val price: BigDecimal,
    @SerialName("q") val qty: BigDecimal,
    @SerialName("T") val time: Long,
    @SerialName("m") val isBuyerMaker: Boolean,
)

/** A trade of any product, in the form that the venue uses. */
data class BinancePublicTrade(
    val id: Long,
    val price: BigDecimal,
    val qty: BigDecimal,
    val time: Long,
    val isBuyerMaker: Boolean,
)

/**
 * The statistics of a symbol over the last 24 hours. On spot and USDⓈ-M, [volume] is in the base
 * asset, and [quoteVolume] is sent as well. On COIN-M, [volume] is in contracts, and [baseVolume]
 * is sent as well. For a symbol that Binance no longer serves, the response has no fields at all.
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

/** The price of a symbol's last trade. */
@Serializable data class BinancePrice(val symbol: String, val price: BigDecimal)

/**
 * A symbol's last price and its change over the last 24 hours. [priceChangePercent] is a
 * percentage, so `-1.5` is a fall of 1.5 percent.
 */
@Serializable
data class BinanceDayTicker(
    val symbol: String,
    val lastPrice: BigDecimal,
    val priceChangePercent: BigDecimal? = null,
)

/**
 * The mark price, index price and indicative funding of a futures symbol. For a dated contract, the
 * next funding time is zero and the rate is zero or blank.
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
 * One candle. Binance sends it as an array, in which [volume] is the sixth value and [otherVolume]
 * is the eighth. On spot and USDⓈ-M they are the volumes in the base and the quote asset. On COIN-M
 * they are the number of contracts and the volume in the base asset. Both are zero for candles of
 * the mark or index price.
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

/** The kinds of candle that Binance has: of trades, of the mark price and of the index price. */
enum class BinanceKlineSeries(internal val path: String) {
  TRADED("klines"),
  MARK("markPriceKlines"),
  /** Requested by `pair` and not by symbol, because all contracts of a pair share one index. */
  INDEX("indexPriceKlines"),
}

/** One funding of a perpetual: its time, its rate and the mark price used to calculate it. */
@Serializable
data class BinanceFundingRate(
    val symbol: String,
    val fundingTime: Long,
    val fundingRate: BigDecimal,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val markPrice: BigDecimal? = null,
)
