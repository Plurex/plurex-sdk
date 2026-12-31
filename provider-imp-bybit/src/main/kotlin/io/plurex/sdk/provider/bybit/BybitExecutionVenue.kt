package io.plurex.sdk.provider.bybit

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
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
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketCatalogue
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.execution.venue.requireCredential
import io.plurex.sdk.execution.venue.requireRead
import io.plurex.sdk.execution.venue.requireStream
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.client.BybitV5Ticker
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.venue.BYBIT_BOOK_READ_DEPTH
import io.plurex.sdk.provider.bybit.venue.BYBIT_BOOK_STREAM_DEPTH
import io.plurex.sdk.provider.bybit.venue.BYBIT_STREAM_GROUPS
import io.plurex.sdk.provider.bybit.venue.BybitBookStream
import io.plurex.sdk.provider.bybit.venue.BybitKlineStream
import io.plurex.sdk.provider.bybit.venue.BybitTickerStream
import io.plurex.sdk.provider.bybit.venue.BybitTopStream
import io.plurex.sdk.provider.bybit.venue.BybitTradeStream
import io.plurex.sdk.provider.bybit.venue.bookTime
import io.plurex.sdk.provider.bybit.venue.requireTopicsFit
import io.plurex.sdk.provider.bybit.venue.toBybitInterval
import io.plurex.sdk.provider.bybit.venue.toBybitKlineSeries
import io.plurex.sdk.provider.bybit.venue.toCandle
import io.plurex.sdk.provider.bybit.venue.toFundingPeriod
import io.plurex.sdk.provider.bybit.venue.toIndicativeFunding
import io.plurex.sdk.provider.bybit.venue.toMarketStatistics
import io.plurex.sdk.provider.bybit.venue.toOpenInterest
import io.plurex.sdk.provider.bybit.venue.toOrderBookL1
import io.plurex.sdk.provider.bybit.venue.toOrderBookL2
import io.plurex.sdk.provider.bybit.venue.toPrice
import io.plurex.sdk.provider.bybit.venue.toTrade
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Bybit as an execution venue, over the public market data of its V5 API. It covers the spot
 * markets, the linear and inverse perpetuals and the dated futures. It needs no credential, and
 * ignores one that is sent.
 *
 * The venue keeps nothing but the market catalogue, which the caller creates and closes. A read
 * makes one request to Bybit and converts the answer. A stream opens one connection to the public
 * endpoint of its markets' product, and subscribes to all of those markets as it opens. The state
 * of a stream is lost when it ends, and a stream does not reconnect.
 *
 * All data comes from Bybit and nothing is emulated. Bybit pushes candles of trades at every
 * interval, and it has a book of one level for the best bid and ask.
 */
class BybitExecutionVenue(
    private val client: BybitV5MarketDataApi,
    private val markets: VenueMarketCatalogue,
    private val clock: Clock = Clock.System,
) : ExecutionVenue {

  override val venue =
      Venue(
          id = BYBIT_ID,
          capabilities = CAPABILITIES,
          supportedInstrumentTypes =
              listOf(
                  InstrumentType.SPOT,
                  InstrumentType.PERP,
                  InstrumentType.PERP_INV,
                  InstrumentType.FUTURE,
                  InstrumentType.FUTURE_INV,
              ),
          credential = null,
          streamGroups = BYBIT_STREAM_GROUPS,
      )

  override suspend fun refreshMarkets(maxAge: Duration) = markets.refresh(maxAge)

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> =
      markets.list(query, cursor)

  override suspend fun getMarket(instrument: Instrument): VenueMarket = markets.get(instrument)

  override suspend fun getOrderBookL2(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL2 {
    val market = read(VenueCall.GET_ORDER_BOOK_L2, instrument, credential)
    val book = client.getOrderBook(market.product, market.symbol, BYBIT_BOOK_READ_DEPTH)
    return book.toOrderBookL2(bookTime(book.cts, book.ts), clock.now())
  }

  override suspend fun getOrderBookL1(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL1 {
    val market = read(VenueCall.GET_ORDER_BOOK_L1, instrument, credential)
    val book = client.getOrderBook(market.product, market.symbol, limit = 1)
    return book.toOrderBookL1(bookTime(book.cts, book.ts), clock.now())
  }

  override suspend fun getRecentTrades(instrument: Instrument, credential: Credential?) =
      recentTrades(read(VenueCall.GET_RECENT_TRADES, instrument, credential))

  override suspend fun getPrice(
      instrument: Instrument,
      kind: PriceKind,
      credential: Credential?,
  ): Price =
      ticker(read(VenueCall.GET_PRICE, instrument, credential, kind)) {
          _,
          ticker,
          observedAt,
          receivedAt ->
        ticker.toPrice(kind, observedAt, receivedAt)
      }

  override suspend fun getMarketStatistics(
      instrument: Instrument,
      credential: Credential?,
  ): MarketStatistics =
      ticker(read(VenueCall.GET_MARKET_STATISTICS, instrument, credential), STATISTICS)

  override suspend fun getIndicativeFunding(
      instrument: Instrument,
      credential: Credential?,
  ): IndicativeFunding =
      ticker(read(VenueCall.GET_INDICATIVE_FUNDING, instrument, credential), FUNDING)

  override suspend fun getOpenInterest(
      instrument: Instrument,
      credential: Credential?,
  ): OpenInterest = ticker(read(VenueCall.GET_OPEN_INTEREST, instrument, credential), OPEN_INTEREST)

  /**
   * Bybit lists candles newest first, and a request gives the latest start time that a page may
   * hold. The first page is asked for from the last candle that has ended. Each later page starts
   * from the candle before the oldest one of the page before it. A candle is listed only once it
   * ended at least [CANDLE_SETTLES] ago, because Bybit can still change a candle for a moment after
   * its end.
   */
  override suspend fun listCandles(
      query: CandlesQuery,
      kind: PriceKind,
      interval: CandleInterval,
      cursor: String?,
      credential: Credential?,
  ): Page<Candle> {
    venue.requireCredential(credential)
    val market = markets.get(query.instrument)
    val before = (query as? CandlesQuery.ByInstrumentBefore)?.before
    venue.requireRead(VenueCall.LIST_CANDLES, market, kind, interval, before = before != null)
    val settled = clock.now() - CANDLE_SETTLES
    val ended = if (before == null) settled else minOf(before, settled)
    val from =
        cursor?.let { CANDLE_CURSORS.decode(it).of(market.symbol, kind.name, interval.name) }
            ?: (ended - interval.length).toEpochMilliseconds()
    if (from < 0) return Page(emptyList())
    val klines =
        client.getKlines(
            kind.toBybitKlineSeries(),
            market.product,
            market.symbol,
            interval.toBybitInterval(),
            CANDLES_PAGE,
            end = from)
    val candles =
        klines
            .map { it.toCandle(market, interval) }
            .filter { it.endAt <= ended }
            .sortedByDescending { it.startAt }
    val next =
        klines
            .takeIf { it.size >= CANDLES_PAGE }
            ?.minOf { it.start }
            ?.let {
              CANDLE_CURSORS.encode(market.symbol, kind.name, interval.name, (it - 1).toString())
            }
    return Page(candles, next)
  }

  /** Bybit lists the rates newest first. A request gives the latest time that a page may hold. */
  override suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String?,
      credential: Credential?,
  ): Page<FundingPeriod> {
    val market = read(VenueCall.LIST_FUNDING_PERIODS, instrument, credential)
    val from = cursor?.let { FUNDING_CURSORS.decode(it).of(market.symbol) }
    val rates = client.getFundingHistory(market.product, market.symbol, FUNDING_PAGE, from)
    val periods = rates.map { it.toFundingPeriod() }.sortedByDescending { it.fundingTime }
    val next =
        periods
            .takeIf { rates.size >= FUNDING_PAGE }
            ?.last()
            ?.let {
              FUNDING_CURSORS.encode(
                  market.symbol, (it.fundingTime.toEpochMilliseconds() - 1).toString())
            }
    return Page(periods, next)
  }

  override fun subscribeToOrderBookL2s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL2>> =
      stream(
          VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S,
          "orderbook.$BYBIT_BOOK_STREAM_DEPTH",
          instruments,
          credential) {
            BybitBookStream(it, clock)
          }

  override fun subscribeToOrderBookL1s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL1>> =
      stream(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S, "orderbook.1", instruments, credential) {
        BybitTopStream(it, clock)
      }

  override fun subscribeToTrades(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Trade>>> =
      stream(VenueCall.SUBSCRIBE_TO_TRADES, "publicTrade", instruments, credential) {
        BybitTradeStream(it, clock, ::recentTrades)
      }

  override fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential?,
  ): Flow<VenueStreamMessage<Price>> =
      tickers(VenueCall.SUBSCRIBE_TO_PRICES, instruments, credential, kind) {
          _,
          ticker,
          observedAt,
          receivedAt ->
        ticker.toPrice(kind, observedAt, receivedAt)
      }

  override fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<MarketStatistics>> =
      tickers(VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS, instruments, credential, read = STATISTICS)

  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<IndicativeFunding>> =
      tickers(VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS, instruments, credential, read = FUNDING)

  override fun subscribeToOpenInterests(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OpenInterest>> =
      tickers(VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS, instruments, credential, read = OPEN_INTEREST)

  override fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Candle>>> =
      stream(
          VenueCall.SUBSCRIBE_TO_CANDLES,
          "kline.${interval.toBybitInterval()}",
          instruments,
          credential,
          kind,
          interval) { markets ->
            BybitKlineStream(markets, interval) { recentCandles(it, interval) }
          }

  /**
   * The market that a read of [call] is for. Throws if the venue or the market does not support the
   * call.
   */
  private suspend fun read(
      call: VenueCall,
      instrument: Instrument,
      credential: Credential?,
      kind: PriceKind? = null,
  ): VenueMarket {
    venue.requireCredential(credential)
    return markets.get(instrument).also { venue.requireRead(call, it, kind) }
  }

  /**
   * A market's recent trades, oldest first. Asks for the most trades that Bybit returns in one
   * answer.
   */
  private suspend fun recentTrades(market: VenueMarket): List<Trade> {
    val limit = if (market.product == BybitProductType.spot) SPOT_TRADES else CONTRACT_TRADES
    val trades = client.getRecentTrades(market.product, market.symbol, limit)
    val receivedAt = clock.now()
    return trades.map { it.toTrade(receivedAt) }.sortedBy { it.observedAt }
  }

  /** A market's recent candles of trades, oldest first. The last one is still forming. */
  private suspend fun recentCandles(market: VenueMarket, interval: CandleInterval): List<Candle> =
      client
          .getKlines(
              PriceKind.TRADED.toBybitKlineSeries(),
              market.product,
              market.symbol,
              interval.toBybitInterval(),
              CANDLES_PAGE)
          .map { it.toCandle(market, interval) }
          .sortedBy { it.startAt }

  /**
   * Reads the market's ticker now and converts it with [read]. Its time is the time of Bybit's
   * answer.
   */
  private suspend fun <T> ticker(market: VenueMarket, read: TickerRead<T>): T {
    val answer = client.getTicker(market.product, market.symbol)
    val ticker =
        answer.ticker
            ?: throw bybitError(
                ErrorCodes.UPSTREAM_FAILURE, "Bybit has no ticker for ${market.instrument.name()}")
    return read(market, ticker, answer.time?.let { Instant.fromEpochMilliseconds(it) }, clock.now())
  }

  private fun <T : Any> tickers(
      call: VenueCall,
      instruments: List<Instrument>,
      credential: Credential?,
      kind: PriceKind? = null,
      read: TickerRead<T>,
  ): Flow<VenueStreamMessage<T>> =
      stream(call, "tickers", instruments, credential, kind) { BybitTickerStream(it, clock, read) }

  /**
   * One stream of [call] on [instruments]. Before anything is opened, the request is checked
   * against the limits of one stream and of one Bybit connection. It then opens one connection to
   * the endpoint of the markets' product, which [protocol] handles.
   */
  private fun <T> stream(
      call: VenueCall,
      topic: String,
      instruments: List<Instrument>,
      credential: Credential?,
      kind: PriceKind? = null,
      interval: CandleInterval? = null,
      protocol: (List<VenueMarket>) -> StreamProtocol<VenueStreamMessage<T>>,
  ): Flow<VenueStreamMessage<T>> = flow {
    venue.requireCredential(credential)
    val markets = venue.requireStream(call, instruments, kind, interval, ::marketOrNull)
    requireTopicsFit(topic, markets)
    emitAll(client.publicStream(markets.first().product, protocol(markets)))
  }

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
            supportsSubscribeToIndicativeFundings = true,
            supportsGetOpenInterest = true,
            supportsSubscribeToOpenInterests = true,
            supportsListCandles = true,
            supportsSubscribeToCandles = true,
            supportsListFundingPeriods = true,
        )

    val STATISTICS: TickerRead<MarketStatistics> = { market, ticker, observedAt, receivedAt ->
      ticker.toMarketStatistics(market, observedAt, receivedAt)
    }
    val FUNDING: TickerRead<IndicativeFunding> = { _, ticker, observedAt, receivedAt ->
      ticker.toIndicativeFunding(observedAt, receivedAt)
    }
    val OPEN_INTEREST: TickerRead<OpenInterest> = { _, ticker, observedAt, receivedAt ->
      ticker.toOpenInterest(observedAt, receivedAt)
    }

    /** The most trades that Bybit returns in one answer, for a spot market and for a contract. */
    const val SPOT_TRADES = 60
    const val CONTRACT_TRADES = 1000

    /** The number of candles in one page, and in a stream's reset. */
    const val CANDLES_PAGE = 200

    /** The most rates that Bybit returns in one answer. */
    const val FUNDING_PAGE = 200

    /** How long after its end a candle is treated as final. */
    val CANDLE_SETTLES = 2.seconds

    val CANDLE_CURSORS = ListingCursors("bybit-candles", size = 4)
    val FUNDING_CURSORS = ListingCursors("bybit-funding-periods", size = 2)
  }
}

/**
 * Converts a market's ticker into one kind of data, with the times that it was observed and
 * received.
 */
private typealias TickerRead<T> =
    (VenueMarket, BybitV5Ticker, observedAt: Instant?, receivedAt: Instant) -> T

/** The Bybit product of a market. The market's stream group has the same name. */
private val VenueMarket.product: BybitProductType
  get() = BybitProductType.valueOf(streamGroup)

/**
 * The time that a cursor carries. The cursor's other values must match [listing], which identifies
 * the market, kind and interval asked for. A cursor of another listing is refused.
 */
private fun List<String>.of(vararg listing: String): Long {
  if (dropLast(1) != listing.toList()) throw notACursor()
  return last().toCursorMillis()
}
