package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.Page
import kotlinx.coroutines.flow.Flow

/**
 * One execution venue: a place where markets trade and prices form. It has the calls of the
 * contract `plurex.execution.venues.v1`, with the same meaning.
 *
 * Nothing is kept but the market catalogue. A read makes one request to the venue and converts the
 * answer. A stream is one connection to the venue, its messages converted, opened when the flow is
 * collected and closed when collection stops.
 *
 * Every call except the catalogue's takes the caller's [Credential], or null when the caller sent
 * none. [venue] says whether a credential is taken and whether one is required. A call that is
 * refused or fails throws [ExecutionHostException]. A call the venue or the market does not support
 * throws it with [ErrorCodes.NOT_SUPPORTED] before anything is sent.
 *
 * A stream names its markets when it is opened: at least one, each only once, all from one stream
 * group (markets that can share a stream), and no more than the group's limit, if any. It first
 * delivers a [VenueStreamMessage.Reset] for each market, then an [VenueStreamMessage.Update] for
 * each change, in the same form on every venue. It never ends except with an error, and it does not
 * reconnect: whoever collects it opens a new one.
 */
interface ExecutionVenue {
  /** The venue as it describes itself: its ID, what it supports, and the credential it takes. */
  val venue: Venue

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

  /** Candles of one price kind and one interval. The candle now forming is not listed. */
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
   * Nothing is promised about where a reset's recent trades meet the first update: a trade can be
   * in both, or in neither. Where trades have IDs, a collector can tell.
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

/**
 * What a provider plugin gives a gateway besides its hosts: the venues it reads. An exchange's
 * plugin offers that exchange's own venue.
 */
interface ExecutionVenueSource {
  /**
   * The venues this provider plugin offers. The gateway asks for them when it starts, and does not
   * ask again once it has an answer.
   *
   * Answer when each venue is ready to be called. A venue that holds its markets in memory loads
   * them here first, with [VenueMarketCatalogue.warmUp], so that no call has to wait for them.
   *
   * Throw an exception when the venues cannot be listed now, for example when the provider cannot
   * be reached. The gateway then starts without them, prints the exception's message, and asks
   * again after one second, then after longer waits, up to one minute apart. When this answers, the
   * gateway adds the venues.
   *
   * Answer or throw quickly. A gateway that starts waits up to 15 seconds for the answer before it
   * serves without these venues. It ends a call to this that takes more than 30 seconds, and asks
   * again later. Until this answers or throws, the gateway prints nothing about this plugin.
   */
  suspend fun venues(): List<ExecutionVenue>
}
