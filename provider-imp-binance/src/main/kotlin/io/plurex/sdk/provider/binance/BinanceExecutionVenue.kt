package io.plurex.sdk.provider.binance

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
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinancePremiumIndex
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceStreamChannel
import io.plurex.sdk.provider.binance.client.BinanceTicker
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.venue.BINANCE_BOOK_READ_DEPTH
import io.plurex.sdk.provider.binance.venue.BINANCE_STREAM_GROUPS
import io.plurex.sdk.provider.binance.venue.BinanceBookStream
import io.plurex.sdk.provider.binance.venue.BinanceKlineStream
import io.plurex.sdk.provider.binance.venue.BinanceMarkStream
import io.plurex.sdk.provider.binance.venue.BinanceTickerStream
import io.plurex.sdk.provider.binance.venue.BinanceTopStream
import io.plurex.sdk.provider.binance.venue.BinanceTradeStream
import io.plurex.sdk.provider.binance.venue.product
import io.plurex.sdk.provider.binance.venue.toBinanceInterval
import io.plurex.sdk.provider.binance.venue.toBinanceKlineSeries
import io.plurex.sdk.provider.binance.venue.toCandle
import io.plurex.sdk.provider.binance.venue.toFundingPeriod
import io.plurex.sdk.provider.binance.venue.toIndicativeFunding
import io.plurex.sdk.provider.binance.venue.toMarketStatistics
import io.plurex.sdk.provider.binance.venue.toOpenInterest
import io.plurex.sdk.provider.binance.venue.toOrderBookL1
import io.plurex.sdk.provider.binance.venue.toOrderBookL2
import io.plurex.sdk.provider.binance.venue.toPrice
import io.plurex.sdk.provider.binance.venue.toTrade
import io.plurex.sdk.provider.binance.venue.toTradedPrice
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Binance as an execution venue, built on the public market data of its three APIs. It covers spot
 * markets, USDⓈ-M and COIN-M perpetuals, and their dated futures. It needs no credential, and
 * ignores one that is sent. A venue can be created for only some of the three APIs, and must then
 * use the same ones as its [markets].
 *
 * The venue keeps nothing except the market catalogue, which the caller creates and closes. Each
 * read is one request to Binance. Each stream is one connection to the endpoint of its markets'
 * product, and it subscribes to those markets when it opens. The state of a stream belongs to that
 * stream and is lost when it ends. A stream does not reconnect.
 *
 * All of the data comes directly from Binance, except the stream of the best bid and ask. That
 * stream is the top of the partial book that Binance pushes ten times a second, and it is declared
 * as emulated.
 *
 * Most of Binance's streams push only changes, so the state of each market is read once when the
 * stream opens and is sent as its reset. The mark price stream pushes the full state every second,
 * so its first push is the reset. A book is read again if the levels being followed go beyond the
 * levels that were read. Binance has no stream of open interest, so it can only be read.
 */
class BinanceExecutionVenue(
    private val client: BinanceMarketDataApi,
    private val markets: VenueMarketCatalogue,
    private val clock: Clock = Clock.System,
    products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
) : ExecutionVenue {

  override val venue =
      Venue(
          id = BINANCE_ID,
          capabilities = CAPABILITIES,
          supportedInstrumentTypes =
              BinanceProduct.entries
                  .filter { it in products }
                  .flatMap {
                    when (it) {
                      BinanceProduct.spot -> listOf(InstrumentType.SPOT)
                      BinanceProduct.usdm -> listOf(InstrumentType.PERP, InstrumentType.FUTURE)
                      BinanceProduct.coinm ->
                          listOf(InstrumentType.PERP_INV, InstrumentType.FUTURE_INV)
                    }
                  },
          credential = null,
          streamGroups =
              BINANCE_STREAM_GROUPS.filter { group -> products.any { it.name == group.id } },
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
    return client
        .getDepth(market.product, market.symbol, BINANCE_BOOK_READ_DEPTH)
        .toOrderBookL2(clock.now())
  }

  override suspend fun getOrderBookL1(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL1 {
    val market = read(VenueCall.GET_ORDER_BOOK_L1, instrument, credential)
    return client.getTop(market.product, market.symbol).toOrderBookL1(clock.now())
  }

  override suspend fun getRecentTrades(
      instrument: Instrument,
      credential: Credential?
  ): List<Trade> {
    val market = read(VenueCall.GET_RECENT_TRADES, instrument, credential)
    val trades = client.getRecentTrades(market.product, market.symbol, TRADES)
    val receivedAt = clock.now()
    return trades.map { it.toTrade(receivedAt) }
  }

  override suspend fun getPrice(
      instrument: Instrument,
      kind: PriceKind,
      credential: Credential?,
  ): Price {
    val market = read(VenueCall.GET_PRICE, instrument, credential, kind)
    return if (kind == PriceKind.TRADED) ticker(market).toTradedPrice(clock.now())
    else premiumIndex(market).toPrice(kind, clock.now())
  }

  override suspend fun getMarketStatistics(
      instrument: Instrument,
      credential: Credential?,
  ): MarketStatistics {
    val market = read(VenueCall.GET_MARKET_STATISTICS, instrument, credential)
    return ticker(market).toMarketStatistics(market, clock.now())
  }

  override suspend fun getIndicativeFunding(
      instrument: Instrument,
      credential: Credential?,
  ): IndicativeFunding =
      premiumIndex(read(VenueCall.GET_INDICATIVE_FUNDING, instrument, credential))
          .toIndicativeFunding(clock.now())

  override suspend fun getOpenInterest(
      instrument: Instrument,
      credential: Credential?,
  ): OpenInterest {
    val market = read(VenueCall.GET_OPEN_INTEREST, instrument, credential)
    return client.getOpenInterest(market.product, market.symbol).toOpenInterest(clock.now())
  }

  /**
   * Binance returns the candles that start at or before a given time. The first page therefore
   * starts from the last candle that has ended, and each later page starts just before the oldest
   * candle of the page before it. A candle is listed only once [CANDLE_SETTLES] has passed since it
   * ended, because its last trades reach it slightly late.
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
    val klines = klines(market, kind, interval, endTime = from)
    val candles =
        klines
            .map { it.toCandle(market, interval, kind.toBinanceKlineSeries()) }
            .filter { it.endAt <= ended }
            .sortedByDescending { it.startAt }
    val next =
        klines
            .takeIf { it.size >= CANDLES_PAGE }
            ?.minOf { it.openTime }
            ?.let {
              CANDLE_CURSORS.encode(market.symbol, kind.name, interval.name, (it - 1).toString())
            }
    return Page(candles, next)
  }

  /** Binance returns the rates at or before a given time. */
  override suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String?,
      credential: Credential?,
  ): Page<FundingPeriod> {
    val market = read(VenueCall.LIST_FUNDING_PERIODS, instrument, credential)
    val from = cursor?.let { FUNDING_CURSORS.decode(it).of(market.symbol) }
    val rates = client.getFundingRates(market.product, market.symbol, FUNDING_PAGE, from)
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
          BinanceStreamChannel.BOOKS,
          instruments,
          credential) { markets ->
            BinanceBookStream(
                markets, clock, chained = markets.first().product != BinanceProduct.spot) {
                  client.getDepth(it.product, it.symbol, BINANCE_BOOK_READ_DEPTH)
                }
          }

  override fun subscribeToOrderBookL1s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL1>> =
      stream(
          VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S,
          BinanceStreamChannel.BOOKS,
          instruments,
          credential) { markets ->
            BinanceTopStream(markets, clock) { client.getTop(it.product, it.symbol) }
          }

  override fun subscribeToTrades(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Trade>>> =
      stream(VenueCall.SUBSCRIBE_TO_TRADES, BinanceStreamChannel.MARKET, instruments, credential) {
          markets ->
        BinanceTradeStream(markets, clock) { client.getRecentTrades(it.product, it.symbol, TRADES) }
      }

  override fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential?,
  ): Flow<VenueStreamMessage<Price>> =
      if (kind == PriceKind.TRADED)
          tickers(VenueCall.SUBSCRIBE_TO_PRICES, instruments, credential, kind) {
              _,
              ticker,
              receivedAt ->
            ticker.toTradedPrice(receivedAt)
          }
      else
          marks(VenueCall.SUBSCRIBE_TO_PRICES, instruments, credential, kind) { index, receivedAt ->
            index.toPrice(kind, receivedAt)
          }

  override fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<MarketStatistics>> =
      tickers(VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS, instruments, credential) {
          market,
          ticker,
          receivedAt ->
        ticker.toMarketStatistics(market, receivedAt)
      }

  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<IndicativeFunding>> =
      marks(VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS, instruments, credential) { index, receivedAt
        ->
        index.toIndicativeFunding(receivedAt)
      }

  /** Binance has no stream of open interest, so this call is always refused. */
  override fun subscribeToOpenInterests(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OpenInterest>> =
      stream(
          VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS,
          BinanceStreamChannel.MARKET,
          instruments,
          credential) {
            error("No market of Binance's has a stream of open interest")
          }

  override fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Candle>>> =
      stream(
          VenueCall.SUBSCRIBE_TO_CANDLES,
          BinanceStreamChannel.MARKET,
          instruments,
          credential,
          kind,
          interval) { markets ->
            val series = kind.toBinanceKlineSeries()
            BinanceKlineStream(markets, series, interval) { market ->
              klines(market, kind, interval, endTime = null).map {
                it.toCandle(market, interval, series)
              }
            }
          }

  /**
   * The market to use for a read of [call], after checking that the venue and the market support
   * it.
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

  private suspend fun ticker(market: VenueMarket): BinanceTicker =
      client.getTicker(market.product, market.symbol)
          ?: throw binanceError(
              ErrorCodes.UPSTREAM_FAILURE, "Binance has no ticker for ${market.instrument.name()}")

  private suspend fun premiumIndex(market: VenueMarket): BinancePremiumIndex =
      client.getPremiumIndex(market.product, market.symbol)
          ?: throw binanceError(
              ErrorCodes.UPSTREAM_FAILURE,
              "Binance has no mark price for ${market.instrument.name()}")

  /**
   * A page of a market's candles, oldest first. Index candles are requested by Binance's `pair`,
   * and all others by symbol.
   */
  private suspend fun klines(
      market: VenueMarket,
      kind: PriceKind,
      interval: CandleInterval,
      endTime: Long?,
  ) =
      client.getKlines(
          kind.toBinanceKlineSeries(),
          market.product,
          if (kind == PriceKind.INDEX) pairOf(market.symbol) else market.symbol,
          interval.toBinanceInterval(),
          CANDLES_PAGE,
          endTime)

  private fun <T : Any> tickers(
      call: VenueCall,
      instruments: List<Instrument>,
      credential: Credential?,
      kind: PriceKind? = null,
      convert: (VenueMarket, BinanceTicker, receivedAt: Instant) -> T,
  ): Flow<VenueStreamMessage<T>> =
      stream(call, BinanceStreamChannel.MARKET, instruments, credential, kind) { markets ->
        BinanceTickerStream(markets, clock, { client.getTicker(it.product, it.symbol) }, convert)
      }

  private fun <T : Any> marks(
      call: VenueCall,
      instruments: List<Instrument>,
      credential: Credential?,
      kind: PriceKind? = null,
      convert: (BinancePremiumIndex, receivedAt: Instant) -> T,
  ): Flow<VenueStreamMessage<T>> =
      stream(call, BinanceStreamChannel.MARKET, instruments, credential, kind) { markets ->
        BinanceMarkStream(markets, clock, convert)
      }

  /**
   * Opens one stream of [call] for [instruments]. The request is first checked against the limits
   * of a single stream. The stream then opens one connection to the markets' product, at the
   * endpoint that serves [channel], and [protocol] handles its messages.
   */
  private fun <T> stream(
      call: VenueCall,
      channel: BinanceStreamChannel,
      instruments: List<Instrument>,
      credential: Credential?,
      kind: PriceKind? = null,
      interval: CandleInterval? = null,
      protocol: (List<VenueMarket>) -> StreamProtocol<VenueStreamMessage<T>>,
  ): Flow<VenueStreamMessage<T>> = flow {
    venue.requireCredential(credential)
    val markets = venue.requireStream(call, instruments, kind, interval, ::marketOrNull)
    emitAll(client.publicStream(markets.first().product, channel, protocol(markets)))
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
            supportsSubscribeToOpenInterests = false,
            supportsListCandles = true,
            supportsSubscribeToCandles = true,
            supportsListFundingPeriods = true,
        )

    /**
     * The most trades that Binance returns in one response, for both spot trades and aggregate
     * trades.
     */
    const val TRADES = 1000

    /** The number of candles in one page, and in a stream's reset. */
    const val CANDLES_PAGE = 200

    /**
     * The number of rates in one page. It is the most that Binance allows at its lower request
     * weight.
     */
    const val FUNDING_PAGE = 200

    /** How long after it ends a candle is treated as final. */
    val CANDLE_SETTLES = 2.seconds

    val CANDLE_CURSORS = ListingCursors("binance-candles", size = 4)
    val FUNDING_CURSORS = ListingCursors("binance-funding-periods", size = 2)
  }
}

/**
 * The time in a cursor, after checking that the cursor belongs to this listing. Its other values
 * must equal [listing]. A cursor for another market, price kind or interval is rejected.
 */
private fun List<String>.of(vararg listing: String): Long {
  if (dropLast(1) != listing.toList()) throw notACursor()
  return last().toCursorMillis()
}
