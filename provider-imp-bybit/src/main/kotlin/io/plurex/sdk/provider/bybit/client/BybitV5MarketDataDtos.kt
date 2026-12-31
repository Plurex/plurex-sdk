package io.plurex.sdk.provider.bybit.client

import io.plurex.sdk.provider.lib.json.BigDecimalEmptyStringSerializer
import io.plurex.sdk.provider.lib.json.BigDecimalSerializer
import io.plurex.sdk.provider.lib.json.LongEmptyStringSerializer
import java.math.BigDecimal
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Bybit's public market data in the format that Bybit sends, over REST and on its public streams.
 */

/**
 * A whole book, or the levels of a book that changed. Each level is a price and the total size at
 * that price. In a change, a size of zero means that the level is gone. [u] numbers the messages of
 * a stream at one depth, and is 1 on the book that Bybit sends after a restart. [seq] orders books
 * across depths.
 */
@Serializable
data class BybitV5Book(
    val s: String,
    val b: List<List<@Serializable(with = BigDecimalSerializer::class) BigDecimal>>,
    val a: List<List<@Serializable(with = BigDecimalSerializer::class) BigDecimal>>,
    val u: Long? = null,
    val seq: Long? = null,
    /**
     * When the matching engine produced the book, in milliseconds. Set here only in a REST answer.
     */
    val cts: Long? = null,
    /** When Bybit sent the book, in milliseconds. Set here only in a REST answer. */
    val ts: Long? = null,
)

/** One push of an `orderbook` topic: a `snapshot`, which is a whole book, or a `delta`. */
@Serializable
data class BybitV5BookPush(
    val topic: String,
    val type: String,
    val data: BybitV5Book,
    val ts: Long? = null,
    val cts: Long? = null,
)

/** One public trade from the recent-trade endpoint. */
@Serializable
data class BybitV5PublicTrade(
    val execId: String,
    @Serializable(with = BigDecimalSerializer::class) val price: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val size: BigDecimal,
    val side: BybitSideV5,
    /** When the trade was matched, in milliseconds. */
    val time: String,
)

/** One public trade from the `publicTrade` topic, which uses one-letter field names. */
@Serializable
data class BybitV5TradePushed(
    @SerialName("i") val id: String,
    @SerialName("p") @Serializable(with = BigDecimalSerializer::class) val price: BigDecimal,
    @SerialName("v") @Serializable(with = BigDecimalSerializer::class) val size: BigDecimal,
    @SerialName("S") val side: BybitSideV5,
    @SerialName("T") val time: Long,
)

/** One push of a `publicTrade` topic: trades in the order they were matched. */
@Serializable data class BybitV5TradePush(val topic: String, val data: List<BybitV5TradePushed>)

/**
 * A market's ticker. A field is null if Bybit does not report it for the market, or reports it as
 * an empty string. A spot ticker has no mark price, index price, funding or open interest. A spot
 * ticker from the stream has no best bid and ask either.
 */
@Serializable
data class BybitV5Ticker(
    val symbol: String,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val lastPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val indexPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val markPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val prevPrice24h: BigDecimal? = null,
    /** The change of the price over the last 24 hours, as a fraction: `0.015` is a rise of 1.5%. */
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val price24hPcnt: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val highPrice24h: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val lowPrice24h: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val volume24h: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val turnover24h: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val openInterest: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val fundingRate: BigDecimal? = null,
    @Serializable(with = LongEmptyStringSerializer::class) val nextFundingTime: Long? = null,
)

/** The answer to a read of one ticker. [time] is when Bybit answered, in milliseconds. */
data class BybitV5TickerAnswer(val time: Long?, val ticker: BybitV5Ticker?)

/**
 * One candle. [volume] and [turnover] are null on a candle of the mark or index price, which has no
 * trades.
 */
data class BybitV5Kline(
    val start: Long,
    val open: BigDecimal,
    val high: BigDecimal,
    val low: BigDecimal,
    val close: BigDecimal,
    val volume: BigDecimal? = null,
    val turnover: BigDecimal? = null,
)

/** The candles of one read. Each row is start, open, high, low, close, then volume and turnover. */
@Serializable data class BybitV5KlineRows(val list: List<List<String>>)

/** A candle from a `kline` topic. It is either still forming or has just closed. */
@Serializable
data class BybitV5KlinePushed(
    val start: Long,
    @Serializable(with = BigDecimalSerializer::class) val open: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val high: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val low: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val close: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val volume: BigDecimal,
    @Serializable(with = BigDecimalSerializer::class) val turnover: BigDecimal,
) {
  fun toKline() = BybitV5Kline(start, open, high, low, close, volume, turnover)
}

@Serializable data class BybitV5KlinePush(val topic: String, val data: List<BybitV5KlinePushed>)

/**
 * A past funding rate of a perpetual. [fundingRateTimestamp] is when it applied, in milliseconds.
 */
@Serializable
data class BybitV5FundingRate(
    val symbol: String,
    @Serializable(with = BigDecimalSerializer::class) val fundingRate: BigDecimal,
    val fundingRateTimestamp: String,
)

/**
 * A subscription to topics of a public stream. Bybit sends one answer for each frame and echoes its
 * [reqId], which shows which topics the answer is about.
 */
@Serializable
data class BybitV5PublicSubRequest(
    val op: String = "subscribe",
    @SerialName("req_id") val reqId: String,
    val args: List<String>,
)
