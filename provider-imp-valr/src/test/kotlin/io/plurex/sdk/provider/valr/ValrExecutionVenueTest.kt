package io.plurex.sdk.provider.valr

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.ExecutionVenueSource
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.StreamGroup
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueCredential
import java.math.BigDecimal
import java.util.ServiceLoader
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrExecutionVenueTest {
  private val now = Instant.parse("2026-12-02T21:30:30Z")
  private val clock =
      object : Clock {
        override fun now() = now
      }
  private val valr = FakeValrMarketData(clock).withVenueMarkets()
  private val testObj = ValrExecutionVenue(valr, clock)

  private val btcZar = Instrument.Spot("BTC", "ZAR")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val bnbUsdc = Instrument.Spot("BNB", "USDC")
  private val ltcBtc = Instrument.Spot("LTC", "BTC")
  private val key = Credential.ApiKey(VALR_ID, "read-key", "read-secret")

  private fun bd(value: String) = BigDecimal(value)

  private fun codeOf(block: suspend () -> Any?) =
      (runCatching { runBlocking { block() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  /** The reads made of VALR since the markets were loaded. */
  private fun reads() = valr.calls.drop(4)

  @Test
  fun `the venue describes itself, with a key of VALR's that it takes and does not require`() {
    assertThat(testObj.venue.id).isEqualTo("valr")
    assertThat(testObj.venue.supportedInstrumentTypes)
        .containsExactly(InstrumentType.SPOT, InstrumentType.PERP)
    assertThat(testObj.venue.credential)
        .isEqualTo(VenueCredential("valr", listOf(CredentialType.API_KEY), required = false))
    assertThat(testObj.venue.streamGroups)
        .containsExactly(StreamGroup("trade", maxMarketsPerStream = null))
    assertThat(testObj.venue.capabilities)
        .isEqualTo(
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
                supportsListFundingPeriods = true))
    assertThat(valr.calls).isEmpty()
  }

  @Test
  fun `the provider offers the one venue, and is named as a source of venues`() {
    val venues = runBlocking { ValrProvider(FakeValrClient(), valr).venues() }

    assertThat(venues.map { it.venue.id }).containsExactly(VALR_ID)
    assertThat(venues.single()).isInstanceOf(ValrExecutionVenue::class)
    val named =
        ServiceLoader.load(ExecutionVenueSource::class.java).stream().map { it.type() }.toList()
    assertThat(named.contains(ValrProvider::class.java)).isTrue()
  }

  @Test
  fun `markets are listed, searched and read by instrument, and loaded once`() {
    val all = runBlocking { testObj.listMarkets() }
    val perps = runBlocking { testObj.listMarkets(MarketsQuery(search = "PERP")) }
    val one = runBlocking { testObj.getMarket(btcPerp) }

    assertThat(all.items.size).isEqualTo(8)
    assertThat(all.nextCursor).isNull()
    assertThat(perps.items.map { it.instrument.name() }.sorted())
        .containsExactly("BTC-USDT-PERP", "ETH-USDT-PERP", "XRP-USDT-PERP")
    assertThat(one.symbol).isEqualTo("BTCUSDTPERP")
    assertThat(codeOf { testObj.getMarket(Instrument.Spot("NO", "PE")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(valr.calls)
        .containsExactly("currencyPairs", "orderTypes", "marketSummary", "futuresInfo")
  }

  @Test
  fun `a book is read from the public route without a key, and to the declared depth`() {
    val book = runBlocking { testObj.getOrderBookL2(btcZar) }

    assertThat(book.bids.size).isEqualTo(40)
    assertThat(book.asks.size).isEqualTo(40)
    assertThat(book.bids.first()).isEqualTo(OrderBookLevel(bd("59999"), bd("1")))
    assertThat(book.asks.first()).isEqualTo(OrderBookLevel(bd("60001"), bd("1")))
    assertThat(book.observedAt).isEqualTo(now)
    assertThat(book.receivedAt).isEqualTo(now)
    assertThat(reads()).containsExactly("orderBook BTCZAR public")
  }

  @Test
  fun `with a key a book and recent trades are read from the routes VALR keeps for a key`() {
    runBlocking {
      testObj.getOrderBookL2(btcZar, key)
      testObj.getOrderBookL1(btcZar, key)
      testObj.getRecentTrades(btcZar, key)
    }

    assertThat(reads())
        .containsExactly(
            "orderBook BTCZAR with read-key",
            "orderBook BTCZAR with read-key",
            "recentTrades BTCZAR with read-key")
  }

  @Test
  fun `the best bid and ask are the top of the book that is read`() {
    val top = runBlocking { testObj.getOrderBookL1(btcZar) }

    assertThat(top.bid).isEqualTo(OrderBookLevel(bd("59999"), bd("1")))
    assertThat(top.ask).isEqualTo(OrderBookLevel(bd("60001"), bd("1")))
    assertThat(reads()).containsExactly("orderBook BTCZAR public")
  }

  @Test
  fun `recent trades are told oldest first, each with its ID and the side that took`() {
    valr.tick()
    valr.tick()
    valr.tick()

    val trades = runBlocking { testObj.getRecentTrades(btcZar) }

    assertThat(trades.map { it.id }).containsExactly("BTCZAR-1", "BTCZAR-2", "BTCZAR-3")
    assertThat(trades.map { it.takerSide })
        .containsExactly(OrderSide.SELL, OrderSide.BUY, OrderSide.SELL)
    assertThat(trades.map { it.price }).containsExactly(bd("60001"), bd("60000"), bd("60001"))
    assertThat(reads()).containsExactly("recentTrades BTCZAR public")
  }

  @Test
  fun `the traded and the mark price, and the statistics, are read from the pair's summary`() {
    val traded = runBlocking { testObj.getPrice(btcPerp, PriceKind.TRADED) }
    val mark = runBlocking { testObj.getPrice(btcPerp, PriceKind.MARK, key) }
    val statistics = runBlocking { testObj.getMarketStatistics(btcPerp) }

    assertThat(traded.price).isEqualTo(bd("60000"))
    assertThat(traded.kind).isEqualTo(PriceKind.TRADED)
    assertThat(mark.price).isEqualTo(bd("60000"))
    assertThat(mark.kind).isEqualTo(PriceKind.MARK)
    assertThat(mark.observedAt).isEqualTo(now)
    assertThat(statistics.high).isEqualTo(bd("60001"))
    assertThat(statistics.low).isEqualTo(bd("59800"))
    assertThat(statistics.previousClose).isEqualTo(bd("59900"))
    assertThat(statistics.volumeBase).isEqualTo(bd("100"))
    assertThat(statistics.open).isNull()
    assertThat(reads())
        .containsExactly(
            "marketSummary BTCUSDTPERP", "marketSummary BTCUSDTPERP", "marketSummary BTCUSDTPERP")
  }

  @Test
  fun `a perpetual's next funding and open interest are read from what VALR says of it now`() {
    val funding = runBlocking { testObj.getIndicativeFunding(btcPerp) }
    val interest = runBlocking { testObj.getOpenInterest(btcPerp) }

    assertThat(funding.rate).isEqualTo(bd("0.0001"))
    assertThat(funding.nextFundingTime).isEqualTo(Instant.parse("2026-12-02T22:00:00Z"))
    assertThat(funding.observedAt).isNull()
    assertThat(interest.amount).isEqualTo(bd("12.5"))
    assertThat(interest.unit).isEqualTo(OpenInterestUnit.BASE_ASSET)
    assertThat(reads()).containsExactly("futuresInfo", "futuresInfo")
  }

  @Test
  fun `a read a market does not have is refused before VALR is asked`() {
    assertThat(codeOf { testObj.getPrice(btcZar, PriceKind.INDEX) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.getIndicativeFunding(btcZar) }).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.getOpenInterest(btcZar) }).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.listFundingPeriods(btcZar) }).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.getPrice(bnbUsdc, PriceKind.TRADED) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.getMarketStatistics(bnbUsdc) }).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.getOrderBookL2(ltcBtc) }).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.getRecentTrades(ltcBtc) }).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(
            codeOf {
              testObj.listCandles(
                  CandlesQuery.ByInstrument(btcZar), PriceKind.TRADED, CandleInterval.HOUR_4)
            })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(
            codeOf {
              testObj.listCandles(
                  CandlesQuery.ByInstrument(ltcBtc), PriceKind.MARK, CandleInterval.HOUR_1)
            })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.getOrderBookL2(Instrument.Spot("NO", "PE")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(reads()).isEmpty()
  }

  @Test
  fun `a credential that is not a key of VALR's is refused before VALR is asked anything`() {
    val other = Credential.ApiKey("bybit", "key", "secret")

    assertThat(codeOf { testObj.getOrderBookL2(btcZar, other) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(codeOf { testObj.getPrice(btcZar, PriceKind.TRADED, other) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(
            codeOf {
              testObj.listCandles(
                  CandlesQuery.ByInstrument(btcZar),
                  PriceKind.TRADED,
                  CandleInterval.HOUR_1,
                  credential = other)
            })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(valr.calls).isEmpty()
  }

  /** Every page of a listing, and the cursors that led from one to the next. */
  private fun <T> pages(page: suspend (String?) -> Page<T>): List<Page<T>> = runBlocking {
    val pages = mutableListOf(page(null))
    while (pages.last().nextCursor != null && pages.size < 10) pages +=
        page(pages.last().nextCursor)
    pages
  }

  @Test
  fun `candles are listed newest first in pages, without the one now forming, to their end`() {
    val pages = pages {
      testObj.listCandles(
          CandlesQuery.ByInstrument(btcZar), PriceKind.TRADED, CandleInterval.HOUR_1, it)
    }

    assertThat(pages.map { it.items.size }).containsExactly(100, 100, 50, 0)
    val candles = pages.flatMap { it.items }
    assertThat(candles.first().startAt).isEqualTo(Instant.parse("2026-12-02T20:00:00Z"))
    assertThat(candles.first().endAt).isEqualTo(Instant.parse("2026-12-02T21:00:00Z"))
    assertThat(candles.zipWithNext().all { (a, b) -> a.startAt == b.endAt }).isTrue()
    assertThat(candles.first().volume?.asset).isEqualTo("BTC")
    assertThat(candles.first().turnover?.asset).isEqualTo("ZAR")
    assertThat(reads())
        .containsExactly(
            "buckets BTCZAR 3600 2026-12-02T20:00:00Z 100",
            "buckets BTCZAR 3600 2026-11-28T16:00:00Z 100",
            "buckets BTCZAR 3600 2026-11-24T12:00:00Z 100",
            "buckets BTCZAR 3600 2026-11-22T10:00:00Z 100")
  }

  @Test
  fun `candles before a time are those that had ended by it`() {
    val before = Instant.parse("2026-12-02T18:30:00Z")

    val page = runBlocking {
      testObj.listCandles(
          CandlesQuery.ByInstrumentBefore(btcPerp, before),
          PriceKind.TRADED,
          CandleInterval.MINUTE_15)
    }
    val onTheEnd = runBlocking {
      testObj.listCandles(
          CandlesQuery.ByInstrumentBefore(btcPerp, Instant.parse("2026-12-02T18:00:00Z")),
          PriceKind.TRADED,
          CandleInterval.HOUR_1)
    }

    assertThat(page.items.first().endAt).isEqualTo(before)
    assertThat(page.items.size).isEqualTo(100)
    assertThat(onTheEnd.items.first().endAt).isEqualTo(Instant.parse("2026-12-02T18:00:00Z"))
    assertThat(reads())
        .containsExactly(
            "buckets BTCUSDTPERP 900 2026-12-02T18:15:00Z 100",
            "buckets BTCUSDTPERP 3600 2026-12-02T17:00:00Z 100")
  }

  @Test
  fun `a time yet to come lists as now does`() {
    val page = runBlocking {
      testObj.listCandles(
          CandlesQuery.ByInstrumentBefore(btcZar, Instant.parse("2027-01-01T00:00:00Z")),
          PriceKind.TRADED,
          CandleInterval.DAY_1)
    }

    assertThat(page.items.first().endAt).isEqualTo(Instant.parse("2026-12-02T00:00:00Z"))
  }

  @Test
  fun `candles of the mark price are listed from VALR's own, with no volume`() {
    val pages = pages {
      testObj.listCandles(
          CandlesQuery.ByInstrument(btcPerp), PriceKind.MARK, CandleInterval.HOUR_1, it)
    }

    val candles = pages.flatMap { it.items }
    assertThat(pages.map { it.items.size }).containsExactly(100, 100, 50, 0)
    assertThat(candles.first().endAt).isEqualTo(Instant.parse("2026-12-02T21:00:00Z"))
    assertThat(candles.zipWithNext().all { (a, b) -> a.startAt == b.endAt }).isTrue()
    assertThat(candles.all { it.volume == null && it.turnover == null }).isTrue()
    assertThat(reads().take(2))
        .containsExactly(
            "markPriceBuckets BTCUSDTPERP 3600 2026-12-02T21:00:00Z",
            "markPriceBuckets BTCUSDTPERP 3600 2026-11-28T17:00:00Z")
  }

  @Test
  fun `a cursor is of the one listing that gave it out`() {
    val query = CandlesQuery.ByInstrument(btcZar)
    val cursor =
        runBlocking { testObj.listCandles(query, PriceKind.TRADED, CandleInterval.HOUR_1) }
            .nextCursor
    val funding = runBlocking { testObj.listFundingPeriods(btcPerp) }.nextCursor

    assertThat(cursor).isNotNull()
    assertThat(codeOf { testObj.listCandles(query, PriceKind.MARK, CandleInterval.HOUR_1, cursor) })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(
            codeOf { testObj.listCandles(query, PriceKind.TRADED, CandleInterval.DAY_1, cursor) })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(
            codeOf {
              testObj.listCandles(
                  CandlesQuery.ByInstrument(btcPerp),
                  PriceKind.TRADED,
                  CandleInterval.HOUR_1,
                  cursor)
            })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(
            codeOf { testObj.listCandles(query, PriceKind.TRADED, CandleInterval.HOUR_1, funding) })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { testObj.listFundingPeriods(btcPerp, cursor) })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { testObj.listFundingPeriods(Instrument.Perp("ETH", "USDT"), funding) })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { testObj.listFundingPeriods(btcPerp, "anything") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `funding periods are listed newest first in pages, each once, to their end`() {
    val pages = pages { testObj.listFundingPeriods(btcPerp, it) }

    assertThat(pages.map { it.items.size }).containsExactly(100, 100, 51)
    val periods = pages.flatMap { it.items }
    assertThat(periods.first().fundingTime).isEqualTo(Instant.parse("2026-12-02T21:00:00Z"))
    assertThat(periods.zipWithNext().all { (a, b) -> a.fundingTime - b.fundingTime == 1.hours })
        .isTrue()
    assertThat(periods.first().interval).isNull()
    assertThat(periods.first().settlementPrice).isNull()
    assertThat(reads())
        .containsExactly(
            "fundingHistory BTCUSDTPERP newest 100",
            "fundingHistory BTCUSDTPERP 2026-11-28T18:00:00Z 100",
            "fundingHistory BTCUSDTPERP 2026-11-24T14:00:00Z 100")
  }

  @Test
  fun `an inactive perpetual still lists the candles of its trades and its funding`() {
    val xrp = Instrument.Perp("XRP", "USDT")

    val candles = runBlocking {
      testObj.listCandles(CandlesQuery.ByInstrument(xrp), PriceKind.TRADED, CandleInterval.DAY_1)
    }
    val funding = runBlocking { testObj.listFundingPeriods(xrp) }

    assertThat(candles.items.size).isEqualTo(100)
    assertThat(funding.items.size).isEqualTo(100)
  }
}
