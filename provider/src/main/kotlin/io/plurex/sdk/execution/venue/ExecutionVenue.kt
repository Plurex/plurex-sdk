package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.Page
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow

/**
 * One execution venue: a place where markets trade and prices form. It has the calls of the
 * contract `plurex.execution.venues.v1`, with the same meaning.
 *
 * A venue keeps nothing except its market catalogue. A read makes one request to the venue and
 * converts the answer. A stream is one connection to the venue, whose messages are converted. It is
 * opened when the flow is collected and closed when collection stops.
 *
 * Every call except those that list or load markets takes the caller's [Credential], or null when
 * the caller sent none. [venue] says whether a credential is taken and whether one is required. A
 * call that is refused or fails throws [ExecutionHostException]. A call that the venue or the
 * market does not support throws it with [ErrorCodes.NOT_SUPPORTED] before anything is sent.
 *
 * A stream names its markets when it is opened. There must be at least one, each named only once.
 * All must be from one stream group, which is a set of markets that can share a stream, and there
 * must be no more than the group's limit, if it has one. The stream first delivers a
 * [VenueStreamMessage.Reset] for each market, and then a [VenueStreamMessage.Update] for each
 * change, in the same form on every venue. It never ends without an error, and it does not
 * reconnect. To go on, the collector opens a new one.
 */
interface ExecutionVenue {
  /** The venue as it describes itself: its ID, what it supports, and the credential it takes. */
  val venue: Venue

  /**
   * Loads the venue's markets, unless the markets it holds were loaded within the last [maxAge]. It
   * works as [io.plurex.sdk.execution.ExecutionHost.refreshMarkets] does for a host.
   */
  suspend fun refreshMarkets(maxAge: Duration)

  suspend fun listMarkets(
      query: MarketsQuery = MarketsQuery(),
      cursor: String? = null,
  ): Page<VenueMarket>

  suspend fun getMarket(instrument: Instrument): VenueMarket

  suspend fun getOrderBookL2(instrument: Instrument, credential: Credential? = null): OrderBookL2

  suspend fun getOrderBookL1(instrument: Instrument, credential: Credential? = null): OrderBookL1

  /** The most recent trades, oldest first, as many as the venue gives in one answer. */
  suspend fun getRecentTrades(instrument: Instrument, credential: Credential? = null): List<Trade>

  suspend fun getPrice(
      instrument: Instrument,
      kind: PriceKind,
      credential: Credential? = null,
  ): Price

  suspend fun getMarketStatistics(
      instrument: Instrument,
      credential: Credential? = null,
  ): MarketStatistics

  suspend fun getIndicativeFunding(
      instrument: Instrument,
      credential: Credential? = null,
  ): IndicativeFunding

  suspend fun getOpenInterest(instrument: Instrument, credential: Credential? = null): OpenInterest

  /** Candles of one price kind and one interval. The candle that is still forming is not listed. */
  suspend fun listCandles(
      query: CandlesQuery,
      kind: PriceKind,
      interval: CandleInterval,
      cursor: String? = null,
      credential: Credential? = null,
  ): Page<Candle>

  suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String? = null,
      credential: Credential? = null,
  ): Page<FundingPeriod>

  fun subscribeToOrderBookL2s(
      instruments: List<Instrument>,
      credential: Credential? = null,
  ): Flow<VenueStreamMessage<OrderBookL2>>

  fun subscribeToOrderBookL1s(
      instruments: List<Instrument>,
      credential: Credential? = null,
  ): Flow<VenueStreamMessage<OrderBookL1>>

  /**
   * A trade that happens around the time of the reset can be in both the reset and the first
   * update, or in neither. If trades have IDs, use them to find duplicates.
   */
  fun subscribeToTrades(
      instruments: List<Instrument>,
      credential: Credential? = null,
  ): Flow<VenueStreamMessage<List<Trade>>>

  fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential? = null,
  ): Flow<VenueStreamMessage<Price>>

  fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential? = null,
  ): Flow<VenueStreamMessage<MarketStatistics>>

  fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential? = null,
  ): Flow<VenueStreamMessage<IndicativeFunding>>

  fun subscribeToOpenInterests(
      instruments: List<Instrument>,
      credential: Credential? = null,
  ): Flow<VenueStreamMessage<OpenInterest>>

  fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential? = null,
  ): Flow<VenueStreamMessage<List<Candle>>>
}
