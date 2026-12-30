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
 * VALR as a venue: what it reports of its spot pairs and its perpetuals, read and followed.
 *
 * A read is one request to VALR. A stream is one trade socket of its own, subscribed once as it
 * opens to the markets it was asked for, and ended when its collector goes or VALR ends it. Nothing
 * is shared between streams and nothing outlasts one, so what each market's stream holds, such as
 * the book it last told, is held for that stream alone. A stream does not connect again: it ends
 * with an error, and following on is its caller's to do.
 *
 * VALR's market data needs no key, so the venue takes one and does not require it. With one, a book
 * and recent trades are read from the routes VALR keeps for a key, which it does not cache, and a
 * stream's socket is signed. Without one they are read from its public routes, which it caches for
 * up to half a minute, and VALR closes a stream's socket fifteen minutes after it opened.
 *
 * The markets are VALR's pairs, read from [markets], which whoever makes the venue closes.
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
          // VALR documents no limit to the pairs of one socket.
          streamGroups = listOf(StreamGroup(VALR_STREAM_GROUP)))

  override suspend fun refreshMarkets(maxAge: Duration) = markets.refresh(maxAge)

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> =
      markets.list(query, cursor)

  override suspend fun getMarket(instrument: Instrument): VenueMarket = markets.get(instrument)

  override suspend fun getOrderBookL2(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL2 = book(VenueCall.GET_ORDER_BOOK_L2, instrument, credential)

  /** The top of the book, which is read as the book is. */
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

  /** The latest trades VALR gives of a pair, a hundred at most, oldest first. */
  private suspend fun recentTrades(pair: Instrument, key: Credential.ApiKey?): List<Trade> {
    val trades = client.recentTrades(pair, key)
    val receivedAt = clock.now()
    // VALR gives them newest first, and trades of one moment keep the order they happened in.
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

  /** VALR gives what it says of its perpetuals in one answer, of all of them. */
  private suspend fun futuresInfo(market: VenueMarket): ValrFuturesInfo =
      client.futuresInfo().firstOrNull { it.currencyPair == market.symbol }
          ?: throw valrError(
              ErrorCodes.UPSTREAM_FAILURE,
              "VALR's futures information does not include ${market.instrument.name()}")

  /**
   * One page of candles, newest first, a hundred at most. VALR counts the candle now forming among
   * its candles, and it is left out: a candle is listed once it has ended. A page is asked for by
   * the time its candles end at or before, which is what a cursor carries.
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

  /** The candles of [market] that end at or before [before], newest first, one page of them. */
  private suspend fun candlesBefore(
      market: VenueMarket,
      kind: PriceKind,
      interval: CandleInterval,
      before: Instant,
  ): List<Candle> {
    val seconds = VALR_CANDLE_SECONDS.getValue(interval)
    // The start of the newest candle that has ended by then.
    val newest =
        Instant.fromEpochSeconds(Math.floorDiv(before.epochSeconds, seconds.toLong()) * seconds) -
            interval.length
    val buckets =
        when (kind) {
          // VALR lists the candles that start at or before the time it is asked with.
          PriceKind.TRADED -> client.buckets(market.instrument, seconds, newest, CANDLES_PAGE)
          // And of the mark price, those that start before it.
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
   * One page of the rates VALR applied to a perpetual, newest first, a hundred at most. A page is
   * asked for by the time its rates were applied before, which is what a cursor carries.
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

  /** The top of each book of a book stream of its own. */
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

  /** VALR sends a pair's last traded price and its mark price in its summary, which has a time. */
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

  /** VALR has no stream of what it expects of a funding: no market has this. */
  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<IndicativeFunding>> =
      stream(VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS, instruments, credential) { _, _ ->
        error("No market of VALR has a stream of indicative funding")
      }

  /** VALR has no stream of open interest: no market has this. */
  override fun subscribeToOpenInterests(
      instruments: List<Instrument>,
      credential: Credential?
  ): Flow<VenueStreamMessage<OpenInterest>> =
      stream(VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS, instruments, credential) { _, _ ->
        error("No market of VALR has a stream of open interest")
      }

  /**
   * Candles of a trade stream of its own, each made from the trades that fall in it. VALR sends a
   * candle only once it is complete, so the one now forming is made here: it starts from the
   * candles VALR lists, the forming one among them, and opens at its first trade as VALR's do. An
   * interval nothing trades in is told flat at the close before it, as VALR lists it.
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
   * One stream of [call] on [instruments]: the credential and the request are held to what the
   * venue takes and to what one stream carries, when the stream is collected and before anything is
   * opened. Then it is what [open] makes of the markets.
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

  /** The key a call was made with, once it is one the venue takes. None is no key. */
  private fun keyOf(credential: Credential?): Credential.ApiKey? =
      venue.requireCredential(credential) as Credential.ApiKey?

  /** The market of [instrument], once it has [call] on the terms asked. */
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

    /** The candles of one page. VALR gives no more than this of the mark price in one answer. */
    const val CANDLES_PAGE = 100

    /** The candles a candle stream's reset starts from, the forming one among them. */
    const val SEED_CANDLES = 100

    /** The most rates VALR gives in one answer. */
    const val FUNDING_PAGE = 100

    val CANDLE_CURSORS = ListingCursors("valr-candles", size = 4)
    val FUNDING_CURSORS = ListingCursors("valr-funding-periods", size = 2)
  }
}

private fun List<VenueMarket>.pairs(): List<Instrument> = map { it.instrument }
