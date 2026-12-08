package io.plurex.sdk.provider.bybit

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.ExecutionVenueSource
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.execution.venue.VenueStreamMessage.Reset
import io.plurex.sdk.execution.venue.VenueStreamMessage.Update
import io.plurex.sdk.provider.bybit.client.BybitProductType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.ServiceLoader
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class BybitExecutionVenueTest {
  private var now = Instant.parse("2026-12-02T10:00:30Z")
  private val clock =
      object : Clock {
        override fun now() = now
      }
  private val bybit = FakeBybitMarketData(clock).apply { withVenueMarkets() }
  private val testObj = BybitExecutionVenue(bybit, clock = clock)

  private val spot = Instrument.Spot("BTC", "USDT")
  private val ethSpot = Instrument.Spot("ETH", "USDT")
  private val perp = Instrument.Perp("BTC", "USDT")
  private val inverse = Instrument.PerpInv("BTC", "USD")
  private val future = Instrument.Future("BTC", "USDT", LocalDate.of(2026, 12, 25))
  private val closed = Instrument.Perp("OLD", "USDT")

  /** The reads made of Bybit beside the listing of its instruments. */
  private fun reads() = bybit.calls.filterNot { it.startsWith("getInstruments") }

  private fun refusal(block: suspend () -> Unit): ExecutionHostException =
      assertThrows<ExecutionHostException> { runBlocking { block() } }

  /** The first [count] messages of a stream, which is then closed. */
  private fun <T> Flow<VenueStreamMessage<T>>.first(count: Int): List<VenueStreamMessage<T>> =
      runBlocking {
        withTimeout(5.seconds) { take(count).toList() }
      }

  @Test
  fun `the venue is Bybit's, takes no credential, and has a stream group for each product`() {
    val venue = testObj.venue

    assertThat(venue.id).isEqualTo("bybit")
    assertThat(venue.credential).isNull()
    assertThat(venue.supportedInstrumentTypes)
        .containsExactly(
            InstrumentType.SPOT,
            InstrumentType.PERP,
            InstrumentType.PERP_INV,
            InstrumentType.FUTURE,
            InstrumentType.FUTURE_INV,
        )
    assertThat(venue.streamGroups.map { it.id }).containsExactly("spot", "linear", "inverse")
    assertThat(venue.capabilities.toString().contains("false")).isEqualTo(false)
  }

  @Test
  fun `the provider offers the one venue, and a gateway finds it as a source of venues`() {
    val venues = runBlocking { BybitProvider(FakeBybitV5Client(), bybit).venues() }

    assertThat(venues.map { it.venue.id }).containsExactly(BYBIT_ID)
    assertThat(venues.single()).isInstanceOf(BybitExecutionVenue::class)
    assertThat(
            ServiceLoader.load(ExecutionVenueSource::class.java)
                .stream()
                .map { it.type() }
                .toList())
        .containsExactly(BybitProvider::class.java)
  }

  @Test
  fun `markets are listed, searched, and read by instrument`() {
    val all = runBlocking { testObj.listMarkets() }.items
    val futures = runBlocking {
      testObj.listMarkets(MarketsQuery(types = listOf(InstrumentType.FUTURE)))
    }

    assertThat(all).hasSize(10)
    assertThat(futures.items.map { it.instrument }).containsExactly(future)
    assertThat(runBlocking { testObj.getMarket(inverse) }.symbol).isEqualTo("BTCUSD")
    assertThat(refusal { testObj.getMarket(Instrument.Spot("NOPE", "USDT")) }.error.code)
        .isEqualTo(ErrorCodes.NOT_FOUND)
  }

  @Test
  fun `a book is read to its declared depth, and the best bid and ask as a book of one level`() {
    val book = runBlocking { testObj.getOrderBookL2(spot) }
    val top = runBlocking { testObj.getOrderBookL1(perp) }

    assertThat(reads()).containsExactly("getOrderBook BTCUSDT 200", "getOrderBook BTCUSDT 1")
    assertThat(book.bids.map { it.price.toInt() }).containsExactly(59_999, 59_998, 59_997)
    assertThat(book.asks.map { it.price.toInt() }).containsExactly(60_001, 60_002, 60_003)
    assertThat(book.observedAt).isEqualTo(now)
    assertThat(book.receivedAt).isEqualTo(now)
    assertThat(top.bid!!.price).isEqualTo(BigDecimal(59_999))
    assertThat(top.ask!!.size).isEqualTo(BigDecimal(2))
  }

  @Test
  fun `recent trades are read oldest first, as many as Bybit gives of the product`() {
    repeat(3) {
      now += 1.seconds
      bybit.tick()
    }

    val trades = runBlocking { testObj.getRecentTrades(spot) }
    runBlocking { testObj.getRecentTrades(perp) }

    assertThat(reads())
        .containsExactly("getRecentTrades BTCUSDT 60", "getRecentTrades BTCUSDT 1000")
    assertThat(trades.map { it.id })
        .containsExactly("spot/BTCUSDT-1", "spot/BTCUSDT-2", "spot/BTCUSDT-3")
    assertThat(trades.map { it.observedAt }).isEqualTo(trades.map { it.observedAt }.sorted())
    assertThat(trades.all { it.takerSide != null }).isEqualTo(true)
  }

  @Test
  fun `each kind of price is read from the ticker as that kind`() {
    val prices = PriceKind.entries.associateWith { runBlocking { testObj.getPrice(perp, it) } }

    assertThat(prices.getValue(PriceKind.TRADED).price).isEqualTo(BigDecimal("60000.0"))
    assertThat(prices.getValue(PriceKind.MARK).price).isEqualTo(BigDecimal("60001.0"))
    assertThat(prices.getValue(PriceKind.INDEX).price).isEqualTo(BigDecimal("60002.0"))
    assertThat(prices.map { it.value.kind }).isEqualTo(PriceKind.entries.toList())
    assertThat(reads())
        .containsExactly("getTicker BTCUSDT", "getTicker BTCUSDT", "getTicker BTCUSDT")
  }

  @Test
  fun `statistics give volume in the base asset, which on an inverse contract is Bybit's turnover`() {
    val linear = runBlocking { testObj.getMarketStatistics(perp) }
    val inverted = runBlocking { testObj.getMarketStatistics(inverse) }

    assertThat(linear.open).isEqualTo(BigDecimal(59_000))
    assertThat(linear.high).isEqualTo(BigDecimal(61_000))
    assertThat(linear.low).isEqualTo(BigDecimal(58_000))
    assertThat(linear.volumeBase).isEqualTo(BigDecimal(100))
    assertThat(linear.volumeQuote).isEqualTo(BigDecimal(6_000_000))
    assertThat(inverted.volumeBase).isEqualTo(BigDecimal(6_000_000))
    assertThat(inverted.volumeQuote).isEqualTo(BigDecimal(100))
  }

  @Test
  fun `funding and open interest are read of a perpetual`() {
    val funding = runBlocking { testObj.getIndicativeFunding(perp) }
    val interest = runBlocking { testObj.getOpenInterest(future) }

    assertThat(funding.rate).isEqualTo(BigDecimal("0.0001"))
    assertThat(funding.nextFundingTime).isEqualTo(now + 8.hours)
    assertThat(interest.amount).isEqualTo(BigDecimal(1_000))
    assertThat(interest.unit).isEqualTo(OpenInterestUnit.CONTRACTS)
  }

  @Test
  fun `a read a market does not have is refused before Bybit is asked`() {
    val refusals =
        listOf(
            refusal { testObj.getPrice(spot, PriceKind.MARK) },
            refusal { testObj.getIndicativeFunding(spot) },
            refusal { testObj.getOpenInterest(spot) },
            refusal { testObj.getIndicativeFunding(future) },
            refusal { testObj.listFundingPeriods(future) },
            refusal {
              testObj.listCandles(
                  CandlesQuery.ByInstrument(future), PriceKind.INDEX, CandleInterval.HOUR_1)
            },
            refusal {
              testObj.listCandles(
                  CandlesQuery.ByInstrument(spot), PriceKind.MARK, CandleInterval.HOUR_1)
            },
            refusal { testObj.getOrderBookL2(closed) },
            refusal { testObj.getPrice(closed, PriceKind.TRADED) },
        )

    assertThat(refusals.map { it.error.code }.distinct()).containsExactly(ErrorCodes.NOT_SUPPORTED)
    assertThat(reads()).isEmpty()
  }

  @Test
  fun `candles are listed newest first, and the candle now forming is not among them`() {
    val page = runBlocking {
      testObj.listCandles(
          CandlesQuery.ByInstrument(spot), PriceKind.TRADED, CandleInterval.MINUTE_1)
    }

    assertThat(page.items).hasSize(200)
    assertThat(page.items.first().startAt).isEqualTo(Instant.parse("2026-12-02T09:59:00Z"))
    assertThat(page.items.first().endAt).isEqualTo(Instant.parse("2026-12-02T10:00:00Z"))
    assertThat(page.items.map { it.startAt })
        .isEqualTo(page.items.map { it.startAt }.sortedDescending())
    assertThat(page.items.first().volume!!.asset).isEqualTo("BTC")
    assertThat(page.items.first().turnover!!.asset).isEqualTo("USDT")
    assertThat(page.nextCursor).isNotNull()
  }

  @Test
  fun `a candle is listed once it has ended a moment ago`() {
    now = Instant.parse("2026-12-02T10:00:01Z")

    val page = runBlocking {
      testObj.listCandles(
          CandlesQuery.ByInstrument(perp), PriceKind.TRADED, CandleInterval.MINUTE_1)
    }

    assertThat(page.items.first().endAt).isEqualTo(Instant.parse("2026-12-02T09:59:00Z"))
  }

  @Test
  fun `the next page of candles carries on from the oldest of the last`() {
    val query = CandlesQuery.ByInstrument(perp)
    val first = runBlocking { testObj.listCandles(query, PriceKind.MARK, CandleInterval.HOUR_1) }
    val second = runBlocking {
      testObj.listCandles(query, PriceKind.MARK, CandleInterval.HOUR_1, first.nextCursor)
    }

    assertThat(second.items).hasSize(200)
    assertThat(second.items.first().endAt).isEqualTo(first.items.last().startAt)
    // A candle of the mark price has no trades to count.
    assertThat(first.items.first().volume).isNull()
    assertThat(first.items.first().turnover).isNull()
    assertThat(reads().first())
        .isEqualTo(
            "getKlines MARK BTCUSDT 60 ${Instant.parse("2026-12-02T09:00:28Z").toEpochMilliseconds()}")
  }

  @Test
  fun `candles before a time end at or before it`() {
    val before = Instant.parse("2026-12-02T09:30:00Z")

    val page = runBlocking {
      testObj.listCandles(
          CandlesQuery.ByInstrumentBefore(inverse, before),
          PriceKind.TRADED,
          CandleInterval.MINUTE_1)
    }
    val ancient = runBlocking {
      testObj.listCandles(
          CandlesQuery.ByInstrumentBefore(inverse, Instant.parse("1969-06-01T00:00:00Z")),
          PriceKind.TRADED,
          CandleInterval.DAY_1)
    }

    assertThat(page.items.first().endAt).isEqualTo(before)
    // An inverse contract is sized in its quote asset.
    assertThat(page.items.first().volume!!.asset).isEqualTo("USD")
    assertThat(page.items.first().turnover!!.asset).isEqualTo("BTC")
    assertThat(ancient.items).isEmpty()
    assertThat(ancient.nextCursor).isNull()
  }

  @Test
  fun `a cursor of another listing of candles is not one of this`() {
    val query = CandlesQuery.ByInstrument(perp)
    val cursor =
        runBlocking { testObj.listCandles(query, PriceKind.TRADED, CandleInterval.HOUR_1) }
            .nextCursor

    val refusals =
        listOf(
            refusal { testObj.listCandles(query, PriceKind.TRADED, CandleInterval.HOUR_2, cursor) },
            refusal { testObj.listCandles(query, PriceKind.MARK, CandleInterval.HOUR_1, cursor) },
            refusal {
              testObj.listCandles(
                  CandlesQuery.ByInstrument(Instrument.Perp("ETH", "USDT")),
                  PriceKind.TRADED,
                  CandleInterval.HOUR_1,
                  cursor)
            },
            refusal {
              testObj.listCandles(query, PriceKind.TRADED, CandleInterval.HOUR_1, "nonsense")
            },
            refusal { testObj.listFundingPeriods(perp, cursor) },
        )

    assertThat(refusals.map { it.error.code }.distinct())
        .containsExactly(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `funding periods are listed newest first, a page after a page, also of a closed perpetual`() {
    val first = runBlocking { testObj.listFundingPeriods(perp) }
    val second = runBlocking { testObj.listFundingPeriods(perp, first.nextCursor) }
    val ofClosed = runBlocking { testObj.listFundingPeriods(closed) }

    assertThat(first.items).hasSize(200)
    assertThat(first.items.first().fundingTime).isEqualTo(Instant.parse("2026-12-02T08:00:00Z"))
    assertThat(first.items.first().rate).isEqualTo(BigDecimal("0.0001"))
    assertThat(second.items.first().fundingTime).isEqualTo(first.items.last().fundingTime - 8.hours)
    assertThat(ofClosed.items).hasSize(200)
  }

  @Test
  fun `a stream is one connection to its product, with its markets subscribed to as it opens`() {
    val resets = testObj.subscribeToOrderBookL2s(listOf(spot, ethSpot)).first(2)

    assertThat(resets.map { it.instrument }).containsExactly(spot, ethSpot)
    assertThat(resets.all { it is Reset }).isEqualTo(true)
    assertThat(bybit.connections).containsExactly(BybitProductType.spot)
    assertThat(bybit.frames)
        .containsExactly(
            """{"op":"subscribe","req_id":"0","args":["orderbook.50.BTCUSDT","orderbook.50.ETHUSDT"]}""")
    assertThat(bybit.streams()).isEqualTo(0)
    assertThat(reads()).isEmpty()
  }

  @Test
  fun `every stream resets each market and then updates it`() {
    fun <T> follows(stream: Flow<VenueStreamMessage<T>>) = runBlocking {
      withTimeout(5.seconds) {
        val seen = mutableListOf<VenueStreamMessage<T>>()
        stream.first { message ->
          seen += message
          if (message is Reset) bybit.tick()
          message is Update
        }
        assertThat(seen.first()).isInstanceOf(Reset::class)
        assertThat(seen.last()).isInstanceOf(Update::class)
        assertThat(seen.map { it.instrument }.distinct()).hasSize(1)
      }
    }

    follows(testObj.subscribeToOrderBookL2s(listOf(perp)))
    follows(testObj.subscribeToOrderBookL1s(listOf(inverse)))
    follows(testObj.subscribeToTrades(listOf(spot)))
    for (kind in PriceKind.entries) follows(testObj.subscribeToPrices(listOf(future), kind))
    follows(testObj.subscribeToMarketStatistics(listOf(spot)))
    follows(testObj.subscribeToIndicativeFundings(listOf(perp)))
    follows(testObj.subscribeToOpenInterests(listOf(inverse)))
    follows(testObj.subscribeToCandles(listOf(spot), PriceKind.TRADED, CandleInterval.MINUTE_5))

    assertThat(bybit.connections.distinct())
        .containsExactly(BybitProductType.linear, BybitProductType.inverse, BybitProductType.spot)
    assertThat(bybit.connections).hasSize(10)
    assertThat(bybit.streams()).isEqualTo(0)
  }

  @Test
  fun `trades and candles are reset by a read made as the stream opens`() {
    val trades = testObj.subscribeToTrades(listOf(perp)).first(1).single()
    val candles =
        testObj
            .subscribeToCandles(listOf(perp), PriceKind.TRADED, CandleInterval.MINUTE_1)
            .first(1)
            .single()

    assertThat(reads())
        .containsExactly("getRecentTrades BTCUSDT 1000", "getKlines TRADED BTCUSDT 1 newest")
    assertThat((trades as Reset).value.map { it.id }).containsExactly("linear/BTCUSDT-0")
    val recent = (candles as Reset).value
    assertThat(recent).hasSize(200)
    assertThat(recent.map { it.startAt }).isEqualTo(recent.map { it.startAt }.sorted())
    // The last is the candle now forming.
    assertThat(recent.last().startAt).isEqualTo(Instant.parse("2026-12-02T10:00:00Z"))
    assertThat(recent.last().endAt).isEqualTo(Instant.parse("2026-12-02T10:00:00Z") + 1.minutes)
  }

  @Test
  fun `a stream a market does not have, or of two products, is refused before anything is opened`() {
    val refusals =
        listOf(
            ErrorCodes.NOT_SUPPORTED to testObj.subscribeToPrices(listOf(spot), PriceKind.MARK),
            ErrorCodes.NOT_SUPPORTED to testObj.subscribeToIndicativeFundings(listOf(perp, future)),
            ErrorCodes.NOT_SUPPORTED to
                testObj.subscribeToCandles(listOf(perp), PriceKind.MARK, CandleInterval.HOUR_1),
            ErrorCodes.NOT_SUPPORTED to testObj.subscribeToOrderBookL2s(listOf(closed)),
            ErrorCodes.VALIDATION_FAILED to testObj.subscribeToTrades(listOf(spot, perp)),
            ErrorCodes.VALIDATION_FAILED to testObj.subscribeToTrades(emptyList()),
        )

    for ((code, stream) in refusals) {
      assertThat(refusal { stream.toList() }.error.code).isEqualTo(code)
    }
    assertThat(bybit.connections).isEmpty()
    assertThat(reads()).isEmpty()
  }

  @Test
  fun `a market Bybit lists and will not stream ends the stream, naming it`() {
    bybit.unserved += "ETHUSDT"

    val ended = refusal { testObj.subscribeToOrderBookL1s(listOf(spot, ethSpot)).toList() }

    assertThat(ended.error.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(ended.error.message).contains("ETH-USDT-SPOT")
    assertThat(bybit.streams()).isEqualTo(0)
  }
}
