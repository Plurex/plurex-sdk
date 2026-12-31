package io.plurex.sdk.gateway

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandleSeriesSpec
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.CandlesSpec
import io.plurex.sdk.execution.venue.DataSource
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.FundingPeriod
import io.plurex.sdk.execution.venue.FundingPeriodsSpec
import io.plurex.sdk.execution.venue.FundingTerms
import io.plurex.sdk.execution.venue.IndicativeFunding
import io.plurex.sdk.execution.venue.IndicativeFundingSpec
import io.plurex.sdk.execution.venue.MarketIncrements
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OpenInterest
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL1Spec
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookL2Spec
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.Price
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.PriceSpec
import io.plurex.sdk.execution.venue.PricesSpec
import io.plurex.sdk.execution.venue.StatisticsField
import io.plurex.sdk.execution.venue.StatisticsSpec
import io.plurex.sdk.execution.venue.StatisticsWindow
import io.plurex.sdk.execution.venue.StreamGroup
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.TradesSpec
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueCredential
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketData
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.execution.venue.requireRead
import io.plurex.sdk.execution.venue.requireStream
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/**
 * A venue with one market, a perpetual. It answers every call with a fixed value and records the
 * calls that reach it. It supports every call except reading and following open interest, which it
 * refuses as a real venue would. A stream sends a reset and an update of its value, and then ends.
 *
 * A test can replace the stream of books with [books], and can make a read fail with [onCall].
 */
class StubVenue(id: String = "stub", takes: VenueCredential? = null) : ExecutionVenue {
  override val venue: Venue =
      Venue(
          id = id,
          capabilities =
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
                  supportsListCandles = true,
                  supportsSubscribeToCandles = true,
                  supportsListFundingPeriods = true,
              ),
          supportedInstrumentTypes = listOf(InstrumentType.PERP),
          credential = takes,
          streamGroups = listOf(StreamGroup("linear", maxMarketsPerStream = 2)),
      )

  /** Each call that reached the venue: its name, and its credential. */
  val reached = CopyOnWriteArrayList<Pair<String, Credential?>>()

  /** Runs before a read answers. */
  @Volatile var onCall: suspend () -> Unit = {}

  /** The stream that a subscription to the books returns. */
  @Volatile
  var books: Flow<VenueStreamMessage<OrderBookL2>> =
      flowOf(VenueStreamMessage.Reset(PERP, BOOK), VenueStreamMessage.Update(PERP, CHANGE))

  private suspend fun <T> read(call: VenueCall, credential: Credential?, answer: T): T {
    reached += call.name to credential
    venue.requireRead(call, MARKET, PriceKind.MARK, CandleInterval.HOUR_1)
    onCall()
    return answer
  }

  private fun <T> follow(
      call: VenueCall,
      instruments: List<Instrument>,
      credential: Credential?,
      messages: Flow<VenueStreamMessage<T>>,
  ): Flow<VenueStreamMessage<T>> = flow {
    reached += call.name to credential
    venue.requireStream(call, instruments, PriceKind.MARK, CandleInterval.HOUR_1) {
      MARKET.takeIf { market -> market.instrument == it }
    }
    messages.collect { emit(it) }
  }

  private fun <T> resetThenUpdate(value: T): Flow<VenueStreamMessage<T>> =
      flowOf(VenueStreamMessage.Reset(PERP, value), VenueStreamMessage.Update(PERP, value))

  override suspend fun refreshMarkets(maxAge: Duration) {}

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> =
      Page(listOf(MARKET).filter { query.base == null || query.base == it.instrument.base })

  override suspend fun getMarket(instrument: Instrument): VenueMarket =
      MARKET.takeIf { it.instrument == instrument }
          ?: throw ExecutionHostException(
              ExecutionError(ErrorCodes.NOT_FOUND, "The venue has no such market"))

  override suspend fun getOrderBookL2(instrument: Instrument, credential: Credential?) =
      read(VenueCall.GET_ORDER_BOOK_L2, credential, BOOK)

  override suspend fun getOrderBookL1(instrument: Instrument, credential: Credential?) =
      read(VenueCall.GET_ORDER_BOOK_L1, credential, TOP)

  override suspend fun getRecentTrades(instrument: Instrument, credential: Credential?) =
      read(VenueCall.GET_RECENT_TRADES, credential, listOf(TRADE))

  override suspend fun getPrice(instrument: Instrument, kind: PriceKind, credential: Credential?) =
      read(VenueCall.GET_PRICE, credential, MARK.copy(kind = kind))

  override suspend fun getMarketStatistics(instrument: Instrument, credential: Credential?) =
      read(VenueCall.GET_MARKET_STATISTICS, credential, STATISTICS)

  override suspend fun getIndicativeFunding(instrument: Instrument, credential: Credential?) =
      read(VenueCall.GET_INDICATIVE_FUNDING, credential, FUNDING)

  override suspend fun getOpenInterest(instrument: Instrument, credential: Credential?) =
      read(VenueCall.GET_OPEN_INTEREST, credential, OPEN_INTEREST)

  override suspend fun listCandles(
      query: CandlesQuery,
      kind: PriceKind,
      interval: CandleInterval,
      cursor: String?,
      credential: Credential?,
  ) = read(VenueCall.LIST_CANDLES, credential, Page(listOf(CANDLE), "after-${cursor ?: "none"}"))

  override suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String?,
      credential: Credential?,
  ) = read(VenueCall.LIST_FUNDING_PERIODS, credential, Page(listOf(PERIOD)))

  override fun subscribeToOrderBookL2s(instruments: List<Instrument>, credential: Credential?) =
      follow(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S, instruments, credential, books)

  override fun subscribeToOrderBookL1s(instruments: List<Instrument>, credential: Credential?) =
      follow(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S, instruments, credential, resetThenUpdate(TOP))

  override fun subscribeToTrades(instruments: List<Instrument>, credential: Credential?) =
      follow(VenueCall.SUBSCRIBE_TO_TRADES, instruments, credential, resetThenUpdate(listOf(TRADE)))

  override fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential?,
  ) =
      follow(
          VenueCall.SUBSCRIBE_TO_PRICES,
          instruments,
          credential,
          resetThenUpdate(MARK.copy(kind = kind)))

  override fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential?,
  ) =
      follow(
          VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS,
          instruments,
          credential,
          resetThenUpdate(STATISTICS))

  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?,
  ) =
      follow(
          VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS,
          instruments,
          credential,
          resetThenUpdate(FUNDING))

  override fun subscribeToOpenInterests(instruments: List<Instrument>, credential: Credential?) =
      follow(
          VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS,
          instruments,
          credential,
          resetThenUpdate(OPEN_INTEREST))

  override fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential?,
  ) =
      follow(
          VenueCall.SUBSCRIBE_TO_CANDLES, instruments, credential, resetThenUpdate(listOf(CANDLE)))

  companion object {
    val PERP = Instrument.Perp("BTC", "USDT")
    private val AT: Instant = Instant.fromEpochSeconds(1_700_000_000)
    private val both = PriceSpec(DataSource.NATIVE, DataSource.NATIVE)
    private val newestFirst =
        CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

    val MARKET =
        VenueMarket(
            instrument = PERP,
            symbol = "BTC/USDT:USDT",
            contractDetails = ContractDetails(ContractType.LINEAR, "USDT", BigDecimal.ONE, "BTC"),
            status = VenueMarketStatus.Trading,
            increments = MarketIncrements(BigDecimal("0.1"), BigDecimal("0.001")),
            fundingTerms = FundingTerms(8.hours, BigDecimal("0.005"), BigDecimal("-0.005")),
            streamGroup = "linear",
            data =
                VenueMarketData(
                    orderBookL2 = OrderBookL2Spec(DataSource.NATIVE, 200, DataSource.NATIVE, 50),
                    orderBookL1 = OrderBookL1Spec(DataSource.EMULATED, DataSource.EMULATED),
                    trades = TradesSpec(DataSource.NATIVE, DataSource.NATIVE, true, true),
                    prices = PricesSpec(traded = both, mark = both, index = both),
                    statistics =
                        StatisticsSpec(
                            StatisticsWindow.Rolling(24.hours),
                            listOf(StatisticsField.HIGH, StatisticsField.LOW),
                            DataSource.NATIVE,
                            DataSource.NATIVE),
                    indicativeFunding = IndicativeFundingSpec(DataSource.NATIVE, DataSource.NATIVE),
                    candles =
                        CandlesSpec(
                            mark =
                                CandleSeriesSpec(
                                    newestFirst,
                                    newestFirst,
                                    listOf(CandleInterval.HOUR_1),
                                    DataSource.NATIVE,
                                    listOf(CandleInterval.HOUR_1))),
                    fundingPeriods = FundingPeriodsSpec(newestFirst),
                ),
        )

    val BOOK =
        OrderBookL2(
            bids = listOf(OrderBookLevel(BigDecimal("49999.9"), BigDecimal("2"))),
            asks = listOf(OrderBookLevel(BigDecimal("50000.1"), BigDecimal("3"))),
            observedAt = AT,
            receivedAt = AT,
        )

    /** An update of the book that removes the best bid. */
    val CHANGE =
        OrderBookL2(
            bids = listOf(OrderBookLevel(BigDecimal("49999.9"), BigDecimal.ZERO)),
            asks = emptyList(),
            observedAt = null,
            receivedAt = AT,
        )

    val TOP = OrderBookL1(BOOK.bids.single(), BOOK.asks.single(), null, AT)
    val TRADE = Trade("t1", BigDecimal("50000"), BigDecimal("0.5"), OrderSide.SELL, AT, AT)
    val MARK = Price(PriceKind.MARK, BigDecimal("50000.05"), AT, AT)
    val STATISTICS =
        MarketStatistics(
            window = StatisticsWindow.Rolling(24.hours),
            high = BigDecimal("51000"),
            low = BigDecimal("49000"),
            observedAt = null,
            receivedAt = AT,
        )
    val FUNDING = IndicativeFunding(BigDecimal("0.0001"), AT + 8.hours, AT, AT)
    val OPEN_INTEREST = OpenInterest(BigDecimal("1200"), OpenInterestUnit.CONTRACTS, AT, AT)
    val CANDLE =
        Candle(
            startAt = AT,
            endAt = AT + 1.hours,
            open = BigDecimal("50000"),
            high = BigDecimal("50500"),
            low = BigDecimal("49900"),
            close = BigDecimal("50100"),
            volume = AssetValue("BTC", BigDecimal("12.5")),
        )
    val PERIOD =
        FundingPeriod(AT, BigDecimal("0.0001"), 8.hours, BigDecimal("50010"), PriceKind.MARK)
  }
}
