@file:UseSerializers(BigDecimalSerializer::class)

package io.plurex.sdk.provider.valr.client

import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.lib.json.BigDecimalSerializer
import java.math.BigDecimal
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/*
 * What VALR says of its markets to anyone: the answers of its market data routes, and the frames of
 * its trade socket.
 */

/**
 * A pair's book with the orders at one price added up, the best levels of each side: asks from the
 * lowest price up and bids from the highest down. The routes and the socket's
 * `AGGREGATED_ORDERBOOK_UPDATE` give it in this one shape, whole every time.
 */
@Serializable
data class ValrOrderBook(
    @SerialName("Asks") val asks: List<ValrOrderBookLevel> = emptyList(),
    @SerialName("Bids") val bids: List<ValrOrderBookLevel> = emptyList(),
    /** When the book last changed, in ISO-8601. */
    @SerialName("LastChange") val lastChange: String? = null,
    @SerialName("SequenceNumber") val sequenceNumber: Long? = null,
)

@Serializable data class ValrOrderBookLevel(val price: BigDecimal, val quantity: BigDecimal)

/**
 * One trade of a pair, as the routes give it and as the socket's `NEW_TRADE` sends it. [id] is
 * VALR's own ID of the trade, the same in both.
 */
@Serializable
data class ValrTrade(
    val price: BigDecimal,
    val quantity: BigDecimal,
    val currencyPair: String,
    /** When it happened, in ISO-8601. */
    val tradedAt: String,
    /** The side that took: `buy` or `sell`. */
    val takerSide: String? = null,
    val id: String? = null,
    val sequenceId: Long? = null,
)

/**
 * What VALR says of one perpetual now: the rate it expects of the next funding and when that falls,
 * in milliseconds, and the open interest in the base asset.
 */
@Serializable
data class ValrFuturesInfo(
    val currencyPair: String,
    val estimatedFundingRate: BigDecimal? = null,
    val openInterest: BigDecimal? = null,
    val nextFundingRun: Long? = null,
)

/**
 * One candle of a pair's trades. An interval nothing traded in is flat at the last traded price,
 * with no volume.
 */
@Serializable
data class ValrBucket(
    val currencyPairSymbol: String,
    val bucketPeriodInSeconds: Int,
    /** When it starts, in ISO-8601. */
    val startTime: String,
    val open: BigDecimal,
    val high: BigDecimal,
    val low: BigDecimal,
    val close: BigDecimal,
    /** In the base asset. */
    val volume: BigDecimal? = null,
    /** In the quote asset. */
    val quoteVolume: BigDecimal? = null,
)

/** One finalized funding rate of a perpetual, and when it was applied, in ISO-8601. */
@Serializable
data class ValrFundingRate(
    val currencyPair: String,
    val fundingRate: BigDecimal,
    val fundingTime: String,
)

/**
 * The events of VALR's trade socket this client subscribes to, each by the name VALR gives it. A
 * frame of an event has the same name as its type.
 */
enum class ValrTradeStreamEvent {
  AGGREGATED_ORDERBOOK_UPDATE,
  NEW_TRADE,
  MARKET_SUMMARY_UPDATE,
}

/** The types of the frames of VALR's trade socket that are not an event's. */
internal object ValrTradeStreamFrame {
  const val AUTHENTICATED = "AUTHENTICATED"
  const val SUBSCRIBED = "SUBSCRIBED"
  const val ERROR = "ERROR"
  const val RATE_LIMIT_EXCEEDED = "RATE_LIMIT_EXCEEDED"
  const val PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED = "PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED"
  const val PING = "PING"
}

/** What subscribes a trade socket: the whole set of pairs of each event it names. */
@Serializable
data class ValrSubscribeRequest(
    val subscriptions: List<ValrSubscription>,
    val type: String = "SUBSCRIBE",
)

@Serializable data class ValrSubscription(val event: String, val pairs: List<String>)

@Serializable data class ValrPong(val type: String = "PONG")

/** One thing a trade socket said of one of the pairs it was opened for. */
sealed interface ValrTradeStreamMessage {
  val pair: Instrument

  /** VALR took the subscription of [pair]. It comes before anything else of the pair. */
  data class Subscribed(override val pair: Instrument) : ValrTradeStreamMessage

  data class OrderBook(override val pair: Instrument, val book: ValrOrderBook) :
      ValrTradeStreamMessage

  data class NewTrade(override val pair: Instrument, val trade: ValrTrade) : ValrTradeStreamMessage

  data class MarketSummary(override val pair: Instrument, val summary: ValrMarketSummary) :
      ValrTradeStreamMessage
}
