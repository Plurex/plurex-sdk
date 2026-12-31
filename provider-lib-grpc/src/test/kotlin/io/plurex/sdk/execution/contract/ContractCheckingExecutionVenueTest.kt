package io.plurex.sdk.execution.contract

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isSameAs
import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.DataSource
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.MarketIncrements
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.StatisticsSpec
import io.plurex.sdk.execution.venue.StatisticsWindow
import io.plurex.sdk.execution.venue.StreamGroup
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.TradesSpec
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketData
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.execution.venue.VenueStreamMessage
import java.math.BigDecimal
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Tests the venue that checks another venue's answers against the contract's rules. An answer that
 * breaks a rule is caught, on a call and on a stream, and the error names the call, the path and
 * the rule. An answer that keeps every rule is passed on unchanged, and so is anything the venue
 * throws.
 */
class ContractCheckingExecutionVenueTest {
  /** A venue that gives the answers a test sets, and supports no other call. */
  private class Scripted : ExecutionVenue {
    override var venue: Venue =
        Venue(
            id = "scripted",
            capabilities =
                VenueCapabilities(supportsGetOrderBookL2 = true, supportsSubscribeToTrades = true),
            supportedInstrumentTypes = listOf(InstrumentType.SPOT),
            streamGroups = listOf(StreamGroup("spot", maxMarketsPerStream = 10)),
        )
    var market: VenueMarket = MARKET
    var book: () -> OrderBookL2 = { BOOK }
    var recent: List<Trade> = listOf(TRADE)
    var trades: Flow<VenueStreamMessage<List<Trade>>> =
        flowOf(VenueStreamMessage.Reset(SPOT, listOf(TRADE)))

    override suspend fun refreshMarkets(maxAge: Duration) {}

    override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> =
        Page(listOf(market))

    override suspend fun getMarket(instrument: Instrument): VenueMarket = market

    override suspend fun getOrderBookL2(instrument: Instrument, credential: Credential?) = book()

    override suspend fun getRecentTrades(instrument: Instrument, credential: Credential?) = recent

    override fun subscribeToTrades(instruments: List<Instrument>, credential: Credential?) = trades

    private fun notHere(): Nothing =
        throw ExecutionHostException(ExecutionError(ErrorCodes.NOT_SUPPORTED, "Not here"))

    override suspend fun getOrderBookL1(instrument: Instrument, credential: Credential?) = notHere()

    override suspend fun getPrice(
        instrument: Instrument,
        kind: PriceKind,
        credential: Credential?
    ) = notHere()

    override suspend fun getMarketStatistics(instrument: Instrument, credential: Credential?) =
        notHere()

    override suspend fun getIndicativeFunding(instrument: Instrument, credential: Credential?) =
        notHere()

    override suspend fun getOpenInterest(instrument: Instrument, credential: Credential?) =
        notHere()

    override suspend fun listCandles(
        query: CandlesQuery,
        kind: PriceKind,
        interval: CandleInterval,
        cursor: String?,
        credential: Credential?,
    ) = notHere()

    override suspend fun listFundingPeriods(
        instrument: Instrument,
        cursor: String?,
        credential: Credential?,
    ) = notHere()

    override fun subscribeToOrderBookL2s(instruments: List<Instrument>, credential: Credential?) =
        notHere()

    override fun subscribeToOrderBookL1s(instruments: List<Instrument>, credential: Credential?) =
        notHere()

    override fun subscribeToPrices(
        instruments: List<Instrument>,
        kind: PriceKind,
        credential: Credential?,
    ) = notHere()

    override fun subscribeToMarketStatistics(
        instruments: List<Instrument>,
        credential: Credential?,
    ) = notHere()

    override fun subscribeToIndicativeFundings(
        instruments: List<Instrument>,
        credential: Credential?,
    ) = notHere()

    override fun subscribeToOpenInterests(instruments: List<Instrument>, credential: Credential?) =
        notHere()

    override fun subscribeToCandles(
        instruments: List<Instrument>,
        kind: PriceKind,
        interval: CandleInterval,
        credential: Credential?,
    ) = notHere()
  }

  private val scripted = Scripted()
  private val testObj = ContractCheckingExecutionVenue(scripted)

  private fun thrownBy(call: suspend () -> Any?): Throwable? =
      runCatching { runBlocking { call() } }.exceptionOrNull()

  /**
   * The rules that the call's answer broke: the name of the call, and each rule as its path and its
   * ID.
   */
  private fun caught(call: suspend () -> Any?): Pair<String, List<String>>? =
      (thrownBy(call) as? AnswerBreaksContract)?.let { breach ->
        breach.call to breach.broken.map { "${it.path}: ${it.ruleId}" }
      }

  @Test
  fun `an answer that keeps the rules is passed on as the venue gave it`() = runBlocking {
    assertThat(testObj.venue).isSameAs(scripted.venue)
    assertThat(testObj.listMarkets().items).containsExactly(MARKET)
    assertThat(testObj.getMarket(SPOT)).isSameAs(MARKET)
    assertThat(testObj.getOrderBookL2(SPOT)).isSameAs(BOOK)
    assertThat(testObj.getRecentTrades(SPOT)).isSameAs(scripted.recent)
    assertThat(testObj.subscribeToTrades(listOf(SPOT)).toList())
        .containsExactly(VenueStreamMessage.Reset(SPOT, listOf(TRADE)))
  }

  @Test
  fun `a venue described as the contract cannot carry it is caught, by where and which rule`() {
    scripted.venue = scripted.venue.copy(id = "", streamGroups = listOf(StreamGroup("spot", 0)))

    val breach = thrownBy { testObj.venue } as AnswerBreaksContract

    assertThat(breach.call).isEqualTo("venue")
    assertThat(breach.broken.map { "${it.path}: ${it.ruleId}" })
        .containsExactly("id: required", "stream_groups[0].max_markets_per_stream: uint32.gt")
    assertThat(breach.message!!)
        .isEqualTo(
            "The venue's answer to venue breaks the contract: ${breach.broken.joinToString("; ")}")
  }

  @Test
  fun `a market that breaks a rule is caught where it is listed and where it is read`() {
    scripted.market =
        MARKET.copy(
            symbol = "",
            data =
                MARKET.data.copy(
                    statistics = StatisticsSpec(StatisticsWindow.Rolling(24.hours), emptyList())))

    assertThat(caught { testObj.listMarkets() })
        .isEqualTo(
            "ListMarkets" to
                listOf(
                    "items[0].symbol: required",
                    "items[0].data.statistics.supported_fields: repeated.min_items"))
    assertThat(caught { testObj.getMarket(SPOT) })
        .isEqualTo(
            "GetMarket" to
                listOf(
                    "market.symbol: required",
                    "market.data.statistics.supported_fields: repeated.min_items"))
  }

  @Test
  fun `a read that breaks a rule is caught`() {
    scripted.recent = listOf(TRADE, TRADE.copy(id = ""))

    assertThat(caught { testObj.getRecentTrades(SPOT) })
        .isEqualTo("GetRecentTrades" to listOf("trades.trades[1].id: string.min_len"))
  }

  @Test
  fun `a stream message that breaks a rule ends the stream there, after what kept them`() {
    scripted.trades =
        flowOf(
            VenueStreamMessage.Reset(SPOT, listOf(TRADE)),
            VenueStreamMessage.Update(SPOT, listOf(TRADE.copy(id = ""))),
            VenueStreamMessage.Update(SPOT, listOf(TRADE)))
    val received = mutableListOf<VenueStreamMessage<List<Trade>>>()

    val breach = caught { testObj.subscribeToTrades(listOf(SPOT)).collect { received += it } }

    assertThat(received).containsExactly(VenueStreamMessage.Reset(SPOT, listOf(TRADE)))
    assertThat(breach)
        .isEqualTo("SubscribeToTrades" to listOf("update.trades[0].id: string.min_len"))
  }

  @Test
  fun `what the venue throws is thrown as it was`() {
    val refused = ExecutionHostException(ExecutionError(ErrorCodes.RATE_LIMITED, "No more"))
    scripted.book = { throw refused }

    assertThat(thrownBy { testObj.getOrderBookL2(SPOT) }).isNotNull().isSameAs(refused)
    assertThat((thrownBy { testObj.getOpenInterest(SPOT) } as ExecutionHostException).error.code)
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
  }

  private companion object {
    val SPOT = Instrument.Spot("BTC", "USDT")
    val AT: Instant = Instant.fromEpochSeconds(1_700_000_000)

    val MARKET =
        VenueMarket(
            instrument = SPOT,
            symbol = "BTC/USDT",
            contractDetails = ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, "BTC"),
            status = VenueMarketStatus.Trading,
            increments = MarketIncrements(BigDecimal("0.01"), BigDecimal("0.0001")),
            streamGroup = "spot",
            data =
                VenueMarketData(
                    trades =
                        TradesSpec(
                            getSource = DataSource.NATIVE, subscribeSource = DataSource.NATIVE)),
        )

    val BOOK =
        OrderBookL2(
            bids = listOf(OrderBookLevel(BigDecimal("49999"), BigDecimal("2"))),
            asks = listOf(OrderBookLevel(BigDecimal("50001"), BigDecimal("3"))),
            observedAt = null,
            receivedAt = AT,
        )

    val TRADE = Trade("t1", BigDecimal("50000"), BigDecimal("0.5"), OrderSide.BUY, AT, AT)
  }
}
