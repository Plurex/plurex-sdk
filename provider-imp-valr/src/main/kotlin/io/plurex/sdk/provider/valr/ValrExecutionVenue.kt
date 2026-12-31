package io.plurex.sdk.provider.valr

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.notACursor
import io.plurex.sdk.execution.toCursorMillis
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.FundingPeriod
import io.plurex.sdk.execution.venue.IndicativeFunding
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OpenInterest
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.Price
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.StreamGroup
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.TradeCandleOpen
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueCredential
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketCatalogue
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.execution.venue.requireCredential
import io.plurex.sdk.execution.venue.requireRead
import io.plurex.sdk.execution.venue.requireStream
import io.plurex.sdk.execution.venue.toCandles
import io.plurex.sdk.execution.venue.toOrderBookL1
import io.plurex.sdk.execution.venue.toOrderBookL1s
import io.plurex.sdk.provider.valr.client.ValrFuturesInfo
import io.plurex.sdk.provider.valr.client.ValrMarketDataApi
import io.plurex.sdk.provider.valr.client.ValrTradeStreamEvent
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.venue.VALR_CANDLE_SECONDS
import io.plurex.sdk.provider.valr.venue.VALR_STREAM_GROUP
import io.plurex.sdk.provider.valr.venue.toCandle
import io.plurex.sdk.provider.valr.venue.toFundingPeriod
import io.plurex.sdk.provider.valr.venue.toIndicativeFunding
import io.plurex.sdk.provider.valr.venue.toMarketStatistics
import io.plurex.sdk.provider.valr.venue.toObservations
import io.plurex.sdk.provider.valr.venue.toOpenInterest
import io.plurex.sdk.provider.valr.venue.toOrderBookL2
import io.plurex.sdk.provider.valr.venue.toOrderBookL2s
import io.plurex.sdk.provider.valr.venue.toPrice
import io.plurex.sdk.provider.valr.venue.toTrade
import io.plurex.sdk.provider.valr.venue.toTrades
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * VALR as an execution venue. It reads and streams the market data of VALR's spot pairs and
 * perpetuals.
 *
 * A read makes one request to VALR. A stream opens its own trade socket, and subscribes once to all
 * of its markets as the socket opens. It ends when the collector stops or when VALR closes it.
 * Streams share nothing, and the state of a stream, such as its last book, is lost when it ends. A
 * stream does not reconnect. It ends with an error, and the caller must open a new one.
 *
 * VALR's market data needs no API key, so a key is optional. With a key, a book and recent trades
 * are read from VALR's authenticated routes, which are not cached, and a stream's socket is signed.
 * Without a key they are read from the public routes, which VALR caches for up to half a minute,
 * and VALR closes a stream's socket fifteen minutes after it opened.
 *
 * The markets are VALR's pairs, read from [markets]. The caller creates that catalogue and closes
 * it.
 */
class ValrExecutionVenue(
    private val client: ValrMarketDataApi,
    private val markets: VenueMarketCatalogue,
    private val clock: Clock = Clock.System,
) : ExecutionVenue {
  override val venue: Venue =
      Venue(
          id = VALR_ID,
          capabilities = CAPABILITIES,
          supportedInstrumentTypes = VALR_INSTRUMENT_TYPES,
          credential =
              VenueCredential(
                  providerId = VALR_ID,
                  supportedCredentialTypes = listOf(CredentialType.API_KEY),
                  required = false),
          // VALR documents no limit on the number of pairs on one socket.
          streamGroups = listOf(StreamGroup(VALR_STREAM_GROUP)))

  override suspend fun refreshMarkets(maxAge: Duration) = markets.refresh(maxAge)

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> =
      markets.list(query, cursor)

  override suspend fun getMarket(instrument: Instrument): VenueMarket = markets.get(instrument)

  override suspend fun getOrderBookL2(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL2 = book(VenueCall.GET_ORDER_BOOK_L2, instrument, credential)

  /** The top of the book, taken from a read of the whole book. */
  override suspend fun getOrderBookL1(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL1 = book(VenueCall.GET_ORDER_BOOK_L1, instrument, credential).toOrderBookL1()

  private suspend fun book(
      call: VenueCall,
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL2 {
    val key = keyOf(credential)
    val market = market(call, instrument)
    return client.orderBook(market.instrument, key).toOrderBookL2(clock.now())
  }

  override suspend fun getRecentTrades(
      instrument: Instrument,
      credential: Credential?
  ): List<Trade> {
    val key = keyOf(credential)
    val market = market(VenueCall.GET_RECENT_TRADES, instrument)
    return recentTrades(market.instrument, key)
  }

  /** The latest trades of a pair, oldest first. VALR returns at most a hundred. */
  private suspend fun recentTrades(pair: Instrument, key: Credential.ApiKey?): List<Trade> {
    val trades = client.recentTrades(pair, key)
    val receivedAt = clock.now()
    // VALR sends them newest first. Reversing them first keeps trades with the same time in the
    // order they happened.
    return trades.asReversed().map { it.toTrade(receivedAt) }.sortedBy { it.observedAt }
  }

  override suspend fun getPrice(
      instrument: Instrument,
      kind: PriceKind,
      credential: Credential?
  ): Price {
    keyOf(credential)
    val market = market(VenueCall.GET_PRICE, instrument, kind)
    return client.marketSummary(market.instrument).toPrice(kind, clock.now())
  }

  override suspend fun getMarketStatistics(
      instrument: Instrument,
      credential: Credential?
  ): MarketStatistics {
    keyOf(credential)
    val market = market(VenueCall.GET_MARKET_STATISTICS, instrument)
    return client.marketSummary(market.instrument).toMarketStatistics(clock.now())
  }

  override suspend fun getIndicativeFunding(
      instrument: Instrument,
      credential: Credential?
  ): IndicativeFunding {
    keyOf(credential)
    val market = market(VenueCall.GET_INDICATIVE_FUNDING, instrument)
    return futuresInfo(market).toIndicativeFunding(clock.now())
  }

  override suspend fun getOpenInterest(
      instrument: Instrument,
      credential: Credential?
  ): OpenInterest {
    keyOf(credential)
    val market = market(VenueCall.GET_OPEN_INTEREST, instrument)
    return futuresInfo(market).toOpenInterest(clock.now())
  }

  /** VALR returns the data of all its perpetuals in one answer. */
  private suspend fun futuresInfo(market: VenueMarket): ValrFuturesInfo =
      client.futuresInfo().firstOrNull { it.currencyPair == market.symbol }
          ?: throw valrError(
              ErrorCodes.UPSTREAM_FAILURE,
              "VALR's futures information does not include ${market.instrument.name()}")

  /**
   * One page of candles, newest first, at most a hundred. VALR includes the candle that is still
   * forming, but it is left out here, because only ended candles are listed. A cursor carries the
   * time that the candles of its page must end at or before.
   */
  override suspend fun listCandles(
      query: CandlesQuery,
      kind: PriceKind,
      interval: CandleInterval,
      cursor: String?,
      credential: Credential?
  ): Page<Candle> {
    keyOf(credential)
    val asked = (query as? CandlesQuery.ByInstrumentBefore)?.before
    val market =
        market(VenueCall.LIST_CANDLES, query.instrument, kind, interval, before = asked != null)
    val listing = listOf(market.symbol, kind.name, interval.name)
    val paged =
        cursor?.let {
          val values = CANDLE_CURSORS.decode(it)
          if (values.dropLast(1) != listing) throw notACursor()
          Instant.fromEpochMilliseconds(values.last().toCursorMillis())
        }
    val before = listOfNotNull(paged, asked, clock.now()).min()
    val candles = candlesBefore(market, kind, interval, before)
    return Page(
        items = candles,
        nextCursor =
            candles.lastOrNull()?.let {
              CANDLE_CURSORS.encode(
                  *listing.toTypedArray(), it.startAt.toEpochMilliseconds().toString())
            })
  }

  /** One page of [market]'s candles that end at or before [before], newest first. */
  private suspend fun candlesBefore(
      market: VenueMarket,
      kind: PriceKind,
      interval: CandleInterval,
      before: Instant,
  ): List<Candle> {
    val seconds = VALR_CANDLE_SECONDS.getValue(interval)
    // The start of the newest candle that has ended by that time.
    val newest =
        Instant.fromEpochSeconds(Math.floorDiv(before.epochSeconds, seconds.toLong()) * seconds) -
            interval.length
    val buckets =
        when (kind) {
          // For the traded price, VALR lists the candles that start at or before the given time.
          PriceKind.TRADED -> client.buckets(market.instrument, seconds, newest, CANDLES_PAGE)
          // For the mark price, VALR lists the candles that start before the given time.
          PriceKind.MARK ->
              client.markPriceBuckets(market.instrument, seconds, newest + interval.length)
          PriceKind.INDEX ->
              throw valrError(ErrorCodes.NOT_SUPPORTED, "VALR has no index price candles")
        }
    return buckets
        .map { it.toCandle(market, interval) }
        .filter { it.endAt <= before }
        .sortedByDescending { it.startAt }
  }

  /**
   * One page of the funding rates of a perpetual, newest first, at most a hundred. A cursor carries
   * the time that the rates of its page were applied before.
   */
  override suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String?,
      credential: Credential?
  ): Page<FundingPeriod> {
    keyOf(credential)
    val market = market(VenueCall.LIST_FUNDING_PERIODS, instrument)
    val before =
        cursor?.let {
          val (symbol, millis) = FUNDING_CURSORS.decode(it)
          if (symbol != market.symbol) throw notACursor()
          Instant.fromEpochMilliseconds(millis.toCursorMillis())
        }
    val rates = client.fundingHistory(market.instrument, before, FUNDING_PAGE)
    val periods =
        rates
            .map { it.toFundingPeriod() }
            .filter { before == null || it.fundingTime < before }
            .distinctBy { it.fundingTime }
            .sortedByDescending { it.fundingTime }
    return Page(
        items = periods,
        nextCursor =
            periods
                .lastOrNull()
                ?.takeIf { rates.size >= FUNDING_PAGE }
                ?.let {
                  FUNDING_CURSORS.encode(
                      market.symbol, it.fundingTime.toEpochMilliseconds().toString())
                })
  }

  override fun subscribeToOrderBookL2s(
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<OrderBookL2>> =
      books(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S, instruments, credential)

  /** The top of each book, from a separate book stream. */
  override fun subscribeToOrderBookL1s(
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<OrderBookL1>> =
      books(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S, instruments, credential).toOrderBookL1s()

  private fun books(
      call: VenueCall,
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<OrderBookL2>> =
      stream(call, instruments, credential) { markets, key ->
        client
            .tradeStream(ValrTradeStreamEvent.AGGREGATED_ORDERBOOK_UPDATE, markets.pairs(), key)
            .toOrderBookL2s(clock)
      }

  override fun subscribeToTrades(
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<List<Trade>>> =
      stream(VenueCall.SUBSCRIBE_TO_TRADES, instruments, credential) { markets, key ->
        trades(markets, key)
      }

  private fun trades(
      markets: List<VenueMarket>,
      key: Credential.ApiKey?
  ): Flow<VenueStreamMessage<List<Trade>>> =
      client.tradeStream(ValrTradeStreamEvent.NEW_TRADE, markets.pairs(), key).toTrades(clock) {
        recentTrades(it, key)
      }

  /**
   * VALR sends a pair's last traded price and mark price in its market summary, which has a time.
   */
  override fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential?
  ): Flow<VenueStreamMessage<Price>> =
      stream(VenueCall.SUBSCRIBE_TO_PRICES, instruments, credential, kind) { markets, key ->
        summaries(markets, key).toObservations(
            clock,
            same = { a, b -> a.price?.stripTrailingZeros() == b.price?.stripTrailingZeros() }) {
                summary,
                receivedAt ->
              summary.toPrice(kind, receivedAt)
            }
      }

  override fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<MarketStatistics>> =
      stream(VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS, instruments, credential) { markets, key ->
        summaries(markets, key).toObservations(
            clock,
            same = { a, b ->
              a.copy(observedAt = null, receivedAt = b.receivedAt) == b.copy(observedAt = null)
            }) { summary, receivedAt ->
              summary.toMarketStatistics(receivedAt)
            }
      }

  private fun summaries(markets: List<VenueMarket>, key: Credential.ApiKey?) =
      client.tradeStream(ValrTradeStreamEvent.MARKET_SUMMARY_UPDATE, markets.pairs(), key)

  /** VALR has no stream of indicative funding, so no market supports this. */
  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<IndicativeFunding>> =
      stream(VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS, instruments, credential) { _, _ ->
        error("No market of VALR has a stream of indicative funding")
      }

  /** VALR has no stream of open interest, so no market supports this. */
  override fun subscribeToOpenInterests(
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<OpenInterest>> =
      stream(VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS, instruments, credential) { _, _ ->
        error("No market of VALR has a stream of open interest")
      }

  /**
   * Candles built from a separate trade stream. VALR sends a candle only once it is complete, so
   * the forming candle is built here from the trades. The stream starts from the candles that VALR
   * lists, including the forming one. A new candle opens at its first trade, as VALR's candles do.
   * An interval with no trades gets a flat candle at the previous close, as in VALR's listing.
   */
  override fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential?
  ): Flow<VenueStreamMessage<List<Candle>>> =
      stream(VenueCall.SUBSCRIBE_TO_CANDLES, instruments, credential, kind, interval) { markets, key
        ->
        trades(markets, key).toCandles(
            markets, interval, TradeCandleOpen.FIRST_TRADE, clock = clock) { market ->
              client
                  .buckets(
                      market.instrument,
                      VALR_CANDLE_SECONDS.getValue(interval),
                      limit = SEED_CANDLES)
                  .map { it.toCandle(market, interval) }
                  .sortedBy { it.startAt }
            }
      }

  /**
   * One stream of [call] on [instruments]. The credential and the request are checked when the
   * stream is collected, before anything is opened. The stream itself then comes from [open].
   */
  private fun <T> stream(
      call: VenueCall,
      instruments: List<Instrument>,
      credential: Credential?,
      kind: PriceKind? = null,
      interval: CandleInterval? = null,
      open: (List<VenueMarket>, Credential.ApiKey?) -> Flow<VenueStreamMessage<T>>,
  ): Flow<VenueStreamMessage<T>> = flow {
    val key = keyOf(credential)
    val markets = venue.requireStream(call, instruments, kind, interval, ::marketOrNull)
    emitAll(open(markets, key))
  }

  /**
   * The API key of a call, or null if there is none. Throws if the venue does not accept the
   * credential.
   */
  private fun keyOf(credential: Credential?): Credential.ApiKey? =
      venue.requireCredential(credential) as Credential.ApiKey?

  /**
   * The market of [instrument]. Throws if the market does not support [call] with these arguments.
   */
  private suspend fun market(
      call: VenueCall,
      instrument: Instrument,
      kind: PriceKind? = null,
      interval: CandleInterval? = null,
      before: Boolean = false,
  ): VenueMarket =
      markets.get(instrument).also { venue.requireRead(call, it, kind, interval, before) }

  private suspend fun marketOrNull(instrument: Instrument): VenueMarket? =
      try {
        markets.get(instrument)
      } catch (e: ExecutionHostException) {
        if (e.error.code == ErrorCodes.NOT_FOUND) null else throw e
      }

  private companion object {
    val CAPABILITIES =
        VenueCapabilities(
            supportsGetOrderBookL2 = true,
            supportsSubscribeToOrderBookL2s = true,
            supportsGetOrderBookL1 = true,
            supportsSubscribeToOrderBookL1s = true,
            supportsGetRecentTrades = true,
            supportsSubscribeToTrades = true,
            supportsGetPrice = true,
            supportsSubscribeToPrices = true,
            supportsGetMarketStatistics = true,
            supportsSubscribeToMarketStatistics = true,
            supportsGetIndicativeFunding = true,
            supportsSubscribeToIndicativeFundings = false,
            supportsGetOpenInterest = true,
            supportsSubscribeToOpenInterests = false,
            supportsListCandles = true,
            supportsSubscribeToCandles = true,
            supportsListFundingPeriods = true,
        )

    /**
     * The number of candles on one page. For the mark price, VALR returns no more than this at
     * once.
     */
    const val CANDLES_PAGE = 100

    /** The number of candles in a candle stream's reset, including the forming one. */
    const val SEED_CANDLES = 100

    /** The most funding rates that VALR returns in one answer. */
    const val FUNDING_PAGE = 100

    val CANDLE_CURSORS = ListingCursors("valr-candles", size = 4)
    val FUNDING_CURSORS = ListingCursors("valr-funding-periods", size = 2)
  }
}

private fun List<VenueMarket>.pairs(): List<Instrument> = map { it.instrument }
