package io.plurex.sdk.provider.valr.venue

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.FundingPeriod
import io.plurex.sdk.execution.venue.IndicativeFunding
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OpenInterest
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.Price
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.StatisticsWindow
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.provider.valr.FakeValrMarketData
import io.plurex.sdk.provider.valr.client.ValrBucket
import io.plurex.sdk.provider.valr.client.ValrFundingRate
import io.plurex.sdk.provider.valr.client.ValrFuturesInfo
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import io.plurex.sdk.provider.valr.client.ValrOrderBook
import io.plurex.sdk.provider.valr.client.ValrOrderBookLevel
import io.plurex.sdk.provider.valr.client.ValrTrade
import io.plurex.sdk.provider.valr.withVenueMarkets
import java.math.BigDecimal
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrVenueConvertTest {
  private val receivedAt = Instant.parse("2026-12-02T21:30:00Z")
  private val btcPerp = runBlocking {
    ValrVenueMarkets(FakeValrMarketData().withVenueMarkets()).load().first {
      it.instrument == Instrument.Perp("BTC", "USDT")
    }
  }

  private fun bd(value: String) = BigDecimal(value)

  private fun codeOf(block: () -> Any?) =
      (runCatching(block).exceptionOrNull() as? ExecutionHostException)?.error?.code

  @Test
  fun `a book is told to the declared depth, best first, as of when VALR says it changed`() {
    val levels = (1..41).map { ValrOrderBookLevel(bd("100") + bd(it.toString()), bd("1")) }
    val book =
        ValrOrderBook(
                asks = levels.reversed(),
                bids = levels,
                lastChange = "2026-12-02T21:28:49.896Z",
                sequenceNumber = 7)
            .toOrderBookL2(receivedAt)

    assertThat(book.asks.size).isEqualTo(40)
    assertThat(book.asks.first()).isEqualTo(OrderBookLevel(bd("101"), bd("1")))
    assertThat(book.asks.last().price).isEqualTo(bd("140"))
    assertThat(book.bids.size).isEqualTo(40)
    assertThat(book.bids.first().price).isEqualTo(bd("141"))
    assertThat(book.bids.last().price).isEqualTo(bd("102"))
    assertThat(book.observedAt).isEqualTo(Instant.parse("2026-12-02T21:28:49.896Z"))
    assertThat(book.receivedAt).isEqualTo(receivedAt)
  }

  @Test
  fun `a trade is told with VALR's ID, the side that took and when it happened`() {
    val trade =
        ValrTrade(
            price = bd("1036227"),
            quantity = bd("0.00016993"),
            currencyPair = "BTCZAR",
            tradedAt = "2026-12-02T21:16:07.278Z",
            takerSide = "sell",
            id = "trade-1",
            sequenceId = 9)

    assertThat(trade.toTrade(receivedAt))
        .isEqualTo(
            Trade(
                id = "trade-1",
                price = bd("1036227"),
                size = bd("0.00016993"),
                takerSide = OrderSide.SELL,
                observedAt = Instant.parse("2026-12-02T21:16:07.278Z"),
                receivedAt = receivedAt))
    assertThat(trade.copy(takerSide = "buy").toTrade(receivedAt).takerSide).isEqualTo(OrderSide.BUY)
  }

  @Test
  fun `a trade VALR gives no ID, no taker or no time of is a failure of VALR's`() {
    val trade = ValrTrade(bd("1"), bd("1"), "BTCZAR", "2026-12-02T21:16:07.278Z", "sell", "trade-1")

    assertThat(codeOf { trade.copy(id = null).toTrade(receivedAt) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(codeOf { trade.copy(takerSide = null).toTrade(receivedAt) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(codeOf { trade.copy(takerSide = "both").toTrade(receivedAt) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(codeOf { trade.copy(tradedAt = "yesterday").toTrade(receivedAt) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  private val summary =
      ValrMarketSummary(
          currencyPair = "BTCUSDTPERP",
          askPrice = bd("59457"),
          bidPrice = bd("59442"),
          lastTradedPrice = bd("59758"),
          previousClosePrice = bd("60800"),
          baseVolume = bd("1.4664"),
          quoteVolume = bd("87701.0567"),
          highPrice = bd("60800"),
          lowPrice = bd("59275"),
          created = "2026-12-02T21:28:49.896Z",
          changeFromPrevious = bd("-1.71"),
          markPrice = bd("59457"))

  @Test
  fun `the traded and the mark price are read from the summary, as of when it was made`() {
    val made = Instant.parse("2026-12-02T21:28:49.896Z")

    assertThat(summary.toPrice(PriceKind.TRADED, receivedAt))
        .isEqualTo(Price(PriceKind.TRADED, bd("59758"), made, receivedAt))
    assertThat(summary.toPrice(PriceKind.MARK, receivedAt))
        .isEqualTo(Price(PriceKind.MARK, bd("59457"), made, receivedAt))
  }

  @Test
  fun `a price VALR writes as zero, or leaves out, is none`() {
    val none = summary.copy(lastTradedPrice = bd("0"), markPrice = null, lowPrice = bd("0.00"))

    assertThat(none.toPrice(PriceKind.TRADED, receivedAt).price).isNull()
    assertThat(none.toPrice(PriceKind.MARK, receivedAt).price).isNull()
    assertThat(none.toMarketStatistics(receivedAt).low).isNull()
  }

  @Test
  fun `the statistics are the summary's day, with VALR's previous close told as that`() {
    assertThat(summary.toMarketStatistics(receivedAt))
        .isEqualTo(
            MarketStatistics(
                window = StatisticsWindow.Rolling(24.hours),
                open = null,
                high = bd("60800"),
                low = bd("59275"),
                previousClose = bd("60800"),
                volumeBase = bd("1.4664"),
                volumeQuote = bd("87701.0567"),
                observedAt = Instant.parse("2026-12-02T21:28:49.896Z"),
                receivedAt = receivedAt))
  }

  @Test
  fun `the next funding and the open interest are read from what VALR says of the perpetual`() {
    val info =
        ValrFuturesInfo(
            currencyPair = "BTCUSDTPERP",
            estimatedFundingRate = bd("-0.00002"),
            openInterest = bd("12.5"),
            nextFundingRun = 1_796_248_800_000)

    assertThat(info.toIndicativeFunding(receivedAt))
        .isEqualTo(
            IndicativeFunding(
                rate = bd("-0.00002"),
                nextFundingTime = Instant.fromEpochMilliseconds(1_796_248_800_000),
                observedAt = null,
                receivedAt = receivedAt))
    assertThat(info.toOpenInterest(receivedAt))
        .isEqualTo(OpenInterest(bd("12.5"), OpenInterestUnit.BASE_ASSET, null, receivedAt))
  }

  private val bucket =
      ValrBucket(
          currencyPairSymbol = "BTCUSDTPERP",
          bucketPeriodInSeconds = 3600,
          startTime = "2026-12-02T19:00:00Z",
          open = bd("59649"),
          high = bd("59700"),
          low = bd("59421"),
          close = bd("59516"),
          volume = bd("0.146"),
          quoteVolume = bd("8700.5"))

  @Test
  fun `a candle of trades has its volume in the base asset and its turnover in the quote asset`() {
    val candle = bucket.toCandle(btcPerp, CandleInterval.HOUR_1)

    assertThat(candle.startAt).isEqualTo(Instant.parse("2026-12-02T19:00:00Z"))
    assertThat(candle.endAt).isEqualTo(Instant.parse("2026-12-02T20:00:00Z"))
    assertThat(listOf(candle.open, candle.high, candle.low, candle.close))
        .containsExactly(bd("59649"), bd("59700"), bd("59421"), bd("59516"))
    assertThat(candle.volume).isEqualTo(AssetValue("BTC", bd("0.146")))
    assertThat(candle.turnover).isEqualTo(AssetValue("USDT", bd("8700.5")))
  }

  @Test
  fun `a candle of the mark price has no volume and no turnover`() {
    val candle =
        bucket.copy(volume = null, quoteVolume = null).toCandle(btcPerp, CandleInterval.HOUR_1)

    assertThat(candle.volume).isNull()
    assertThat(candle.turnover).isNull()
  }

  @Test
  fun `a candle that does not start on its interval is a failure of VALR's`() {
    assertThat(
            codeOf {
              bucket
                  .copy(startTime = "2026-12-02T19:00:30Z")
                  .toCandle(btcPerp, CandleInterval.HOUR_1)
            })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `a funding rate is told with when it was applied and nothing VALR does not report`() {
    assertThat(
            ValrFundingRate("BTCUSDTPERP", bd("0.00011"), "2026-12-02T19:00:00.000Z")
                .toFundingPeriod())
        .isEqualTo(
            FundingPeriod(
                fundingTime = Instant.parse("2026-12-02T19:00:00Z"),
                rate = bd("0.00011"),
                interval = null,
                settlementPrice = null))
  }
}
