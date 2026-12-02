package io.plurex.sdk.provider.bybit.venue

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.provider.bybit.FakeBybitMarketData
import io.plurex.sdk.provider.bybit.client.BybitSideV5
import io.plurex.sdk.provider.bybit.client.BybitV5Book
import io.plurex.sdk.provider.bybit.client.BybitV5FundingRate
import io.plurex.sdk.provider.bybit.client.BybitV5Kline
import io.plurex.sdk.provider.bybit.client.BybitV5PublicTrade
import io.plurex.sdk.provider.bybit.client.BybitV5Ticker
import io.plurex.sdk.provider.bybit.withVenueMarkets
import java.math.BigDecimal
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class BybitVenueConvertTest {
  private val now = Instant.parse("2026-12-02T10:00:30Z")
  private val markets = runBlocking {
    BybitVenueMarkets(FakeBybitMarketData().apply { withVenueMarkets() }).load()
  }
  private val perp = markets.single { it.instrument.name() == "BTC-USDT-PERP" }

  private fun level(price: Int, size: Int) = listOf(BigDecimal(price), BigDecimal(size))

  @Test
  fun `a book is ordered from the best price out, however Bybit sent it`() {
    val book =
        BybitV5Book(
            s = "BTCUSDT",
            b = listOf(level(98, 1), level(99, 2)),
            a = listOf(level(102, 3), level(101, 4)),
            cts = 1000,
            ts = 2000)

    val whole = book.toOrderBookL2(bookTime(book.cts, book.ts), now)
    val top = book.toOrderBookL1(bookTime(null, book.ts), now)

    assertThat(whole.bids.map { it.price.toInt() }).isEqualTo(listOf(99, 98))
    assertThat(whole.asks.map { it.price.toInt() }).isEqualTo(listOf(101, 102))
    assertThat(whole.observedAt).isEqualTo(Instant.fromEpochMilliseconds(1000))
    assertThat(top.bid).isEqualTo(OrderBookLevel(BigDecimal(99), BigDecimal(2)))
    assertThat(top.ask).isEqualTo(OrderBookLevel(BigDecimal(101), BigDecimal(4)))
    assertThat(top.observedAt).isEqualTo(Instant.fromEpochMilliseconds(2000))
    assertThat(bookTime(null, null)).isNull()
  }

  @Test
  fun `a level with no size is Bybit's failure`() {
    val book = BybitV5Book(s = "BTCUSDT", b = listOf(listOf(BigDecimal.ONE)), a = emptyList())

    val failure = assertThrows<ExecutionHostException> { book.toOrderBookL2(null, now) }

    assertThat(failure.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `a trade carries Bybit's ID, the taker's side and the time it was matched`() {
    val trade =
        BybitV5PublicTrade(
                "e-1", BigDecimal("60000.5"), BigDecimal("0.01"), BybitSideV5.Sell, "1500")
            .toTrade(now)

    assertThat(trade.id).isEqualTo("e-1")
    assertThat(trade.takerSide).isEqualTo(OrderSide.SELL)
    assertThat(trade.observedAt).isEqualTo(Instant.fromEpochMilliseconds(1500))
    assertThat(trade.receivedAt).isEqualTo(now)
    assertThat(
            assertThrows<ExecutionHostException> {
                  BybitV5PublicTrade("e", BigDecimal.ONE, BigDecimal.ONE, BybitSideV5.Buy, "")
                      .toTrade(now)
                }
                .error
                .code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `what a ticker does not report is null, and no kind of price stands in for another`() {
    val spot = BybitV5Ticker(symbol = "BTCUSDT", lastPrice = BigDecimal(60_000))

    assertThat(spot.toPrice(PriceKind.TRADED, null, now).price).isEqualTo(BigDecimal(60_000))
    assertThat(spot.toPrice(PriceKind.MARK, null, now).price).isNull()
    assertThat(spot.toPrice(PriceKind.INDEX, null, now).price).isNull()
    assertThat(spot.toOpenInterest(null, now).amount).isNull()
    assertThat(spot.toIndicativeFunding(null, now).rate).isNull()
    assertThat(spot.toMarketStatistics(perp, null, now).open).isNull()
  }

  @Test
  fun `a ticker of a market that is not funded has no rate and no next funding`() {
    // A dated future's ticker gives both as empty on the stream, and the time as zero when read.
    val pushed =
        BYBIT_STREAM_JSON.decodeFromString<BybitV5Ticker>(
            """{"symbol":"BTCUSDT-25DEC26","fundingRate":"","nextFundingTime":"","markPrice":"1"}""")
    val read = BybitV5Ticker(symbol = "BTCUSDT-25DEC26", nextFundingTime = 0)

    assertThat(pushed.toIndicativeFunding(null, now).rate).isNull()
    assertThat(pushed.toIndicativeFunding(null, now).nextFundingTime).isNull()
    assertThat(read.toIndicativeFunding(null, now).nextFundingTime).isNull()
  }

  @Test
  fun `each interval has Bybit's name for it`() {
    assertThat(CandleInterval.entries.map { it.toBybitInterval() })
        .isEqualTo(listOf("1", "3", "5", "15", "30", "60", "120", "240", "360", "720", "D"))
  }

  @Test
  fun `a candle that starts where none of its interval does is Bybit's failure`() {
    val kline =
        BybitV5Kline(
            start = 1_796_205_630_000,
            open = BigDecimal.ONE,
            high = BigDecimal.ONE,
            low = BigDecimal.ONE,
            close = BigDecimal.ONE)

    val failure =
        assertThrows<ExecutionHostException> { kline.toCandle(perp, CandleInterval.MINUTE_1) }

    assertThat(failure.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(failure.error.message).contains("BTC-USDT-PERP")
  }

  @Test
  fun `a funding period is the rate at its time, and no more than Bybit says`() {
    val period =
        BybitV5FundingRate("BTCUSDT", BigDecimal("0.0001"), "1796198400000").toFundingPeriod()

    assertThat(period.fundingTime).isEqualTo(Instant.fromEpochMilliseconds(1_796_198_400_000))
    assertThat(period.rate).isEqualTo(BigDecimal("0.0001"))
    assertThat(period.interval).isNull()
    assertThat(period.settlementPrice).isNull()
  }
}
