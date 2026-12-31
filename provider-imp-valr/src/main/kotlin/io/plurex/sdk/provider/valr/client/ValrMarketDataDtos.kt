@file:UseSerializers(BigDecimalSerializer::class)

package io.plurex.sdk.provider.valr.client

import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.lib.json.BigDecimalSerializer
import java.math.BigDecimal
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/*
 * VALR's public market data: the answers of its market data routes, and the frames of its trade
 * socket.
 */

/**
 * The best levels of a pair's book, with the orders at each price added together. Asks go from the
 * lowest price up, and bids from the highest price down. The REST routes and the socket's
 * `AGGREGATED_ORDERBOOK_UPDATE` use the same format, and always send the whole book.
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
 * One trade of a pair, from a REST route or from the socket's `NEW_TRADE`. [id] is VALR's ID of the
 * trade, and is the same in both.
 */
@Serializable
data class ValrTrade(
    val price: BigDecimal,
    val quantity: BigDecimal,
    val currencyPair: String,
    /** When it happened, in ISO-8601. */
    val tradedAt: String,
    /** The side of the taker: `buy` or `sell`. */
    val takerSide: String? = null,
    val id: String? = null,
    val sequenceId: Long? = null,
)

/**
 * VALR's current data for one perpetual: the expected next funding rate, the time of that funding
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
 * One candle of a pair's trades. If nothing traded in the interval, the candle is flat at the last
 * traded price and has no volume.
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

/** One final funding rate of a perpetual, and when it was applied, in ISO-8601. */
@Serializable
data class ValrFundingRate(
    val currencyPair: String,
    val fundingRate: BigDecimal,
    val fundingTime: String,
)

/**
 * The events of VALR's trade socket that this client subscribes to. Each has the name that VALR
 * uses, which is also the type of its frames.
 */
enum class ValrTradeStreamEvent {
  AGGREGATED_ORDERBOOK_UPDATE,
  NEW_TRADE,
  MARKET_SUMMARY_UPDATE,
}

/** The other frame types of VALR's trade socket, which are not events. */
internal object ValrTradeStreamFrame {
  const val AUTHENTICATED = "AUTHENTICATED"
  const val SUBSCRIBED = "SUBSCRIBED"
  const val ERROR = "ERROR"
  const val RATE_LIMIT_EXCEEDED = "RATE_LIMIT_EXCEEDED"
  const val PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED = "PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED"
  const val PING = "PING"
}

/** Subscribes a trade socket. For each event it gives the complete set of pairs. */
@Serializable
data class ValrSubscribeRequest(
    val subscriptions: List<ValrSubscription>,
    val type: String = "SUBSCRIBE",
)

@Serializable data class ValrSubscription(val event: String, val pairs: List<String>)

@Serializable data class ValrPong(val type: String = "PONG")

/** One message of a trade socket about one of its pairs. */
sealed interface ValrTradeStreamMessage {
  val pair: Instrument

  /**
   * VALR accepted the subscription of [pair]. This comes before any other message about the pair.
   */
  data class Subscribed(override val pair: Instrument) : ValrTradeStreamMessage

  data class OrderBook(override val pair: Instrument, val book: ValrOrderBook) :
      ValrTradeStreamMessage

  data class NewTrade(override val pair: Instrument, val trade: ValrTrade) : ValrTradeStreamMessage

  data class MarketSummary(override val pair: Instrument, val summary: ValrMarketSummary) :
      ValrTradeStreamMessage
}
