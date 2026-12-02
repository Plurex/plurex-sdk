package io.plurex.sdk.provider.valr.client

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

/**
 * VALR's market data: what it says of its markets to anyone, read and followed.
 *
 * VALR answers its public routes without a key. Where a call takes a [Credential.ApiKey] and is
 * given one, it goes to the route or the socket VALR keeps for a key instead, which VALR does not
 * cache and counts against the key.
 */
interface ValrMarketDataApi : ValrClientPublicApi {

  /** The best levels of [pair]'s book, the orders at one price added up. */
  suspend fun orderBook(pair: Instrument, credential: Credential.ApiKey? = null): ValrOrderBook

  /** The latest trades of [pair], newest first, at most a hundred. */
  suspend fun recentTrades(pair: Instrument, credential: Credential.ApiKey? = null): List<ValrTrade>

  /** Every perpetual VALR is funding now. */
  suspend fun futuresInfo(): List<ValrFuturesInfo>

  /**
   * Candles of [pair]'s trades, each [periodSeconds] long, newest first, flat ones for intervals
   * nothing traded in among them. The newest starts at or before [endTime], and is the one now
   * forming when no [endTime] is given.
   */
  suspend fun buckets(
      pair: Instrument,
      periodSeconds: Int,
      endTime: Instant? = null,
      limit: Int = 100,
  ): List<ValrBucket>

  /**
   * Candles of [pair]'s mark price, each [periodSeconds] long, newest first, a hundred at most. The
   * newest starts before [endTime], and is the one now forming when no [endTime] is given.
   */
  suspend fun markPriceBuckets(
      pair: Instrument,
      periodSeconds: Int,
      endTime: Instant? = null,
  ): List<ValrBucket>

  /**
   * The finalized funding rates of [pair], newest first, those applied before [endTime] where one
   * is given, from the first VALR has.
   */
  suspend fun fundingHistory(
      pair: Instrument,
      endTime: Instant? = null,
      limit: Int = 100,
  ): List<ValrFundingRate>

  /**
   * One trade socket, opened when this is collected and subscribed to [event] for [pairs], which
   * are fixed for its life. Each collection is a socket of its own. With a [credential] the
   * connection is signed; without one VALR closes it after fifteen minutes, which ends the stream
   * with [ErrorCodes.VENUE_CLOSED_STREAM]. It ends with an error, never without one, and does not
   * connect again.
   */
  fun tradeStream(
      event: ValrTradeStreamEvent,
      pairs: List<Instrument>,
      credential: Credential.ApiKey? = null,
  ): Flow<ValrTradeStreamMessage>
}
