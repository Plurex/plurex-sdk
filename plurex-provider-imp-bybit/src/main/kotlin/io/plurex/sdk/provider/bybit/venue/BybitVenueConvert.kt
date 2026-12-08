package io.plurex.sdk.provider.bybit.venue

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.FundingPeriod
import io.plurex.sdk.execution.venue.IndicativeFunding
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OpenInterest
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.Price
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.StatisticsWindow
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.provider.bybit.client.BybitKlineSeries
import io.plurex.sdk.provider.bybit.client.BybitV5Book
import io.plurex.sdk.provider.bybit.client.BybitV5FundingRate
import io.plurex.sdk.provider.bybit.client.BybitV5Kline
import io.plurex.sdk.provider.bybit.client.BybitV5PublicTrade
import io.plurex.sdk.provider.bybit.client.BybitV5Ticker
import io.plurex.sdk.provider.bybit.client.BybitV5TradePushed
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.host.orders.toOrderSide
import java.math.BigDecimal
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/*
 * Bybit's market data as the venue's model has it. Nothing is made up: what Bybit does not report
 * is null, and one kind of price is never read as another.
 */

/** Bybit's statistics cover the 24 hours up to now. */
internal val BYBIT_STATISTICS_WINDOW = StatisticsWindow.Rolling(24.hours)

/** When the matching engine produced a book, and failing that when Bybit sent it. */
internal fun bookTime(cts: Long?, ts: Long?): Instant? =
    (cts ?: ts)?.let { Instant.fromEpochMilliseconds(it) }

/**
 * A book's levels as Bybit gave them, bids from the highest price down and asks from the lowest up.
 * It is a whole book where Bybit sent one, and the levels that changed where it sent those.
 */
internal fun BybitV5Book.toOrderBookL2(observedAt: Instant?, receivedAt: Instant): OrderBookL2 =
    OrderBookL2(
        bids = b.map { it.toLevel() }.sortedByDescending { it.price },
        asks = a.map { it.toLevel() }.sortedBy { it.price },
        observedAt = observedAt,
        receivedAt = receivedAt,
    )

/** The best bid and ask of a book of one level or more. A side with no level has none. */
internal fun BybitV5Book.toOrderBookL1(observedAt: Instant?, receivedAt: Instant): OrderBookL1 =
    OrderBookL1(
        bid = b.map { it.toLevel() }.maxByOrNull { it.price },
        ask = a.map { it.toLevel() }.minByOrNull { it.price },
        observedAt = observedAt,
        receivedAt = receivedAt,
    )

private fun List<BigDecimal>.toLevel(): OrderBookLevel {
  if (size < 2)
      throw bybitError(
          ErrorCodes.UPSTREAM_FAILURE, "A price level in Bybit's order book has no size")
  return OrderBookLevel(price = this[0], size = this[1])
}

internal fun BybitV5PublicTrade.toTrade(receivedAt: Instant): Trade =
    Trade(
        id = execId,
        price = price,
        size = size,
        takerSide = side.toOrderSide(),
        observedAt =
            Instant.fromEpochMilliseconds(
                time.toLongOrNull()
                    ?: throw bybitError(
                        ErrorCodes.UPSTREAM_FAILURE, "A trade from Bybit has no time")),
        receivedAt = receivedAt,
    )

internal fun BybitV5TradePushed.toTrade(receivedAt: Instant): Trade =
    Trade(
        id = id,
        price = price,
        size = size,
        takerSide = side.toOrderSide(),
        observedAt = Instant.fromEpochMilliseconds(time),
        receivedAt = receivedAt,
    )

internal fun BybitV5Ticker.toPrice(kind: PriceKind, observedAt: Instant?, receivedAt: Instant) =
    Price(
        kind = kind,
        price =
            when (kind) {
              PriceKind.TRADED -> lastPrice
              PriceKind.MARK -> markPrice
              PriceKind.INDEX -> indexPrice
            },
        observedAt = observedAt,
        receivedAt = receivedAt,
    )

/**
 * `prevPrice24h` is the price 24 hours ago, so it opens the window. Bybit counts volume in the
 * asset a contract is sized in and turnover in the other: an inverse contract is sized in its quote
 * asset, so its volume is the quote's and its turnover the base's.
 */
internal fun BybitV5Ticker.toMarketStatistics(
    market: VenueMarket,
    observedAt: Instant?,
    receivedAt: Instant,
): MarketStatistics {
  val inverse = market.contractDetails.contractType == ContractType.INVERSE
  return MarketStatistics(
      window = BYBIT_STATISTICS_WINDOW,
      open = prevPrice24h,
      high = highPrice24h,
      low = lowPrice24h,
      volumeBase = if (inverse) turnover24h else volume24h,
      volumeQuote = if (inverse) volume24h else turnover24h,
      observedAt = observedAt,
      receivedAt = receivedAt,
  )
}

/** Bybit gives a market that is not funded a next funding time of zero, which is none. */
internal fun BybitV5Ticker.toIndicativeFunding(observedAt: Instant?, receivedAt: Instant) =
    IndicativeFunding(
        rate = fundingRate,
        nextFundingTime =
            nextFundingTime?.takeIf { it > 0 }?.let { Instant.fromEpochMilliseconds(it) },
        observedAt = observedAt,
        receivedAt = receivedAt,
    )

/**
 * Bybit counts open interest in contracts: one of the base asset on a linear contract and one of
 * the quote asset on an inverse one, as the market's contract details say.
 */
internal fun BybitV5Ticker.toOpenInterest(observedAt: Instant?, receivedAt: Instant) =
    OpenInterest(
        amount = openInterest,
        unit = OpenInterestUnit.CONTRACTS,
        observedAt = observedAt,
        receivedAt = receivedAt,
    )

internal fun PriceKind.toBybitKlineSeries(): BybitKlineSeries =
    when (this) {
      PriceKind.TRADED -> BybitKlineSeries.TRADED
      PriceKind.MARK -> BybitKlineSeries.MARK
      PriceKind.INDEX -> BybitKlineSeries.INDEX
    }

/** Bybit names an interval by its minutes, and a day by `D`. */
internal fun CandleInterval.toBybitInterval(): String =
    when (this) {
      CandleInterval.MINUTE_1 -> "1"
      CandleInterval.MINUTE_3 -> "3"
      CandleInterval.MINUTE_5 -> "5"
      CandleInterval.MINUTE_15 -> "15"
      CandleInterval.MINUTE_30 -> "30"
      CandleInterval.HOUR_1 -> "60"
      CandleInterval.HOUR_2 -> "120"
      CandleInterval.HOUR_4 -> "240"
      CandleInterval.HOUR_6 -> "360"
      CandleInterval.HOUR_12 -> "720"
      CandleInterval.DAY_1 -> "D"
    }

/**
 * A candle of [market], of [interval]. A candle of trades has its volume in the asset the market's
 * contracts are sized in and its turnover in the market's other asset; a candle of the mark or the
 * index price has neither.
 */
internal fun BybitV5Kline.toCandle(market: VenueMarket, interval: CandleInterval): Candle {
  val startAt = Instant.fromEpochMilliseconds(start)
  if (start % interval.length.inWholeMilliseconds != 0L)
      throw bybitError(
          ErrorCodes.UPSTREAM_FAILURE,
          "A candle for ${market.instrument.name()} starts at $startAt, where no " +
              "$interval candle can start")
  val sizedIn = market.contractDetails.contractSizeAsset
  val other = with(market.instrument) { if (sizedIn == base) quote else base }
  return Candle(
      startAt = startAt,
      endAt = startAt + interval.length,
      open = open,
      high = high,
      low = low,
      close = close,
      volume = volume?.let { AssetValue(sizedIn, it) },
      turnover = turnover?.let { AssetValue(other, it) },
  )
}

/**
 * The rate a perpetual was funded at. Bybit's funding history says neither how long the period was
 * nor what it settled at, so a period has neither.
 */
internal fun BybitV5FundingRate.toFundingPeriod(): FundingPeriod =
    FundingPeriod(
        fundingTime =
            Instant.fromEpochMilliseconds(
                fundingRateTimestamp.toLongOrNull()
                    ?: throw bybitError(
                        ErrorCodes.UPSTREAM_FAILURE, "A funding period from Bybit has no time")),
        rate = fundingRate,
    )
