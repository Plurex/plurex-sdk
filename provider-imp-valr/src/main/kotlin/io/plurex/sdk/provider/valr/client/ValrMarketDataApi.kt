package io.plurex.sdk.provider.valr.client

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

/**
 * VALR's public market data, for reads and streams.
 *
 * VALR answers its public routes without an API key. If a call is given a [Credential.ApiKey], it
 * uses VALR's authenticated route or socket instead. VALR does not cache those, and counts the
 * calls against the key.
 */
interface ValrMarketDataApi : ValrClientPublicApi {

  /** The best levels of [pair]'s book. The orders at each price are added together. */
  suspend fun orderBook(pair: Instrument, credential: Credential.ApiKey? = null): ValrOrderBook

  /** The latest trades of [pair], newest first, at most a hundred. */
  suspend fun recentTrades(pair: Instrument, credential: Credential.ApiKey? = null): List<ValrTrade>

  /** Every perpetual that VALR currently funds. */
  suspend fun futuresInfo(): List<ValrFuturesInfo>

  /**
   * Candles of [pair]'s trades, each [periodSeconds] long, newest first. An interval with no trades
   * has a flat candle. The newest candle starts at or before [endTime]. Without an [endTime], it is
   * the one that is still forming.
   */
  suspend fun buckets(
      pair: Instrument,
      periodSeconds: Int,
      endTime: Instant? = null,
      limit: Int = 100,
  ): List<ValrBucket>

  /**
   * Candles of [pair]'s mark price, each [periodSeconds] long, newest first, at most a hundred. The
   * newest candle starts before [endTime]. Without an [endTime], it is the one that is still
   * forming.
   */
  suspend fun markPriceBuckets(
      pair: Instrument,
      periodSeconds: Int,
      endTime: Instant? = null,
  ): List<ValrBucket>

  /**
   * The final funding rates of [pair], newest first, back to the first one that VALR has. If
   * [endTime] is given, only the rates applied before it.
   */
  suspend fun fundingHistory(
      pair: Instrument,
      endTime: Instant? = null,
      limit: Int = 100,
  ): List<ValrFundingRate>

  /**
   * One trade socket, opened when the flow is collected and subscribed to [event] for [pairs]. The
   * pairs cannot change while it is open. Each collection opens a separate socket. With a
   * [credential], the connection request is signed. Without one, VALR closes the socket after
   * fifteen minutes, which ends the stream with [ErrorCodes.VENUE_CLOSED_STREAM]. The flow always
   * ends with an error, and it does not reconnect.
   */
  fun tradeStream(
      event: ValrTradeStreamEvent,
      pairs: List<Instrument>,
      credential: Credential.ApiKey? = null,
  ): Flow<ValrTradeStreamMessage>
}
