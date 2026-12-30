package io.plurex.sdk.provider.binance.venue

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.OrderSide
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
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.provider.binance.client.BinanceDepth
import io.plurex.sdk.provider.binance.client.BinanceFundingRate
import io.plurex.sdk.provider.binance.client.BinanceKline
import io.plurex.sdk.provider.binance.client.BinanceKlineSeries
import io.plurex.sdk.provider.binance.client.BinanceOpenInterest
import io.plurex.sdk.provider.binance.client.BinancePremiumIndex
import io.plurex.sdk.provider.binance.client.BinancePublicTrade
import io.plurex.sdk.provider.binance.client.BinanceTicker
import io.plurex.sdk.provider.binance.client.BinanceTop
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.client.toLevel
import java.math.BigDecimal
import kotlin.time.Instant

/*
 * Binance's market data as the venue's model has it. Nothing is made up: what Binance does not
 * report is null, and one kind of price is never read as another.
 */

internal fun millis(time: Long?): Instant? = time?.let { Instant.fromEpochMilliseconds(it) }

/** Levels as Binance gave them, bids from the highest price down and asks from the lowest up. */
internal fun bookOf(
    bids: List<List<BigDecimal>>,
    asks: List<List<BigDecimal>>,
    observedAt: Instant?,
    receivedAt: Instant,
): OrderBookL2 =
    OrderBookL2(
        bids = bids.map { it.toBookLevel() }.sortedByDescending { it.price },
        asks = asks.map { it.toBookLevel() }.sortedBy { it.price },
        observedAt = observedAt,
        receivedAt = receivedAt,
    )

/**
 * A book that was read. A futures product says when the matching engine made it, and failing that
 * when it was sent; spot says neither.
 */
internal fun BinanceDepth.toOrderBookL2(receivedAt: Instant): OrderBookL2 =
    bookOf(bids, asks, millis(transactionTime ?: eventTime), receivedAt)

private fun List<BigDecimal>.toBookLevel(): OrderBookLevel =
    toLevel().let { (price, size) -> OrderBookLevel(price, size) }

internal fun BinanceTop.toOrderBookL1(receivedAt: Instant): OrderBookL1 =
    OrderBookL1(
        bid = bid?.let { OrderBookLevel(it.first, it.second) },
        ask = ask?.let { OrderBookLevel(it.first, it.second) },
        observedAt = millis(time),
        receivedAt = receivedAt,
    )

/** The taker sold where the buyer was the maker, and bought where the buyer was not. */
internal fun BinancePublicTrade.toTrade(receivedAt: Instant): Trade =
    Trade(
        id = id.toString(),
        price = price,
        size = qty,
        takerSide = if (isBuyerMaker) OrderSide.SELL else OrderSide.BUY,
        observedAt = Instant.fromEpochMilliseconds(time),
        receivedAt = receivedAt,
    )

/** The price of the last trade, as of the end of the statistics it came with. */
internal fun BinanceTicker.toTradedPrice(receivedAt: Instant): Price =
    Price(PriceKind.TRADED, lastPrice, millis(closeTime), receivedAt)

/** The mark or the index price. The traded price is not here, and neither is read as it. */
internal fun BinancePremiumIndex.toPrice(kind: PriceKind, receivedAt: Instant): Price =
    Price(
        kind = kind,
        price =
            when (kind) {
              PriceKind.MARK -> markPrice
              PriceKind.INDEX -> indexPrice
              PriceKind.TRADED -> null
            },
        observedAt = millis(time),
        receivedAt = receivedAt,
    )

/**
 * Binance counts a COIN-M market's volume in contracts and gives the base asset's beside it, so the
 * quote asset's is the contracts at the size of one, which is a fixed amount of it. Spot and USDⓈ-M
 * count in the base asset and give the quote asset's.
 */
internal fun BinanceTicker.toMarketStatistics(
    market: VenueMarket,
    receivedAt: Instant,
): MarketStatistics {
  val inverse = market.contractDetails.contractType == ContractType.INVERSE
  return MarketStatistics(
      window = BINANCE_STATISTICS_WINDOW,
      open = openPrice,
      high = highPrice,
      low = lowPrice,
      previousClose = prevClosePrice,
      volumeBase = if (inverse) baseVolume else volume,
      volumeQuote =
          if (inverse) volume?.multiply(market.contractDetails.contractSize) else quoteVolume,
      observedAt = millis(closeTime),
      receivedAt = receivedAt,
  )
}

/**
 * The funding Binance indicates for a perpetual's next funding. It names the rate as the last one,
 * and it is the rate now forming; a next funding time of zero is none.
 */
internal fun BinancePremiumIndex.toIndicativeFunding(receivedAt: Instant): IndicativeFunding =
    IndicativeFunding(
        rate = lastFundingRate,
        nextFundingTime = millis(nextFundingTime?.takeIf { it > 0 }),
        observedAt = millis(time),
        receivedAt = receivedAt,
    )

/**
 * Binance counts open interest in contracts: one of the base asset on USDⓈ-M, and a fixed amount of
 * the quote asset on COIN-M, as the market's contract details say.
 */
internal fun BinanceOpenInterest.toOpenInterest(receivedAt: Instant): OpenInterest =
    OpenInterest(
        amount = openInterest,
        unit = OpenInterestUnit.CONTRACTS,
        observedAt = millis(time),
        receivedAt = receivedAt,
    )

internal fun PriceKind.toBinanceKlineSeries(): BinanceKlineSeries =
    when (this) {
      PriceKind.TRADED -> BinanceKlineSeries.TRADED
      PriceKind.MARK -> BinanceKlineSeries.MARK
      PriceKind.INDEX -> BinanceKlineSeries.INDEX
    }

/** Binance names an interval by its count and its unit, as `15m`, `4h` and `1d`. */
internal fun CandleInterval.toBinanceInterval(): String =
    when (this) {
      CandleInterval.MINUTE_1 -> "1m"
      CandleInterval.MINUTE_3 -> "3m"
      CandleInterval.MINUTE_5 -> "5m"
      CandleInterval.MINUTE_15 -> "15m"
      CandleInterval.MINUTE_30 -> "30m"
      CandleInterval.HOUR_1 -> "1h"
      CandleInterval.HOUR_2 -> "2h"
      CandleInterval.HOUR_4 -> "4h"
      CandleInterval.HOUR_6 -> "6h"
      CandleInterval.HOUR_12 -> "12h"
      CandleInterval.DAY_1 -> "1d"
    }

/**
 * A candle of [market], of [interval] and of one [series]. A candle of trades has its volume in the
 * asset the market's contracts are sized in and its turnover in the market's other asset: a COIN-M
 * candle counts contracts, each a fixed amount of the quote asset, and gives the base asset's
 * beside them. A candle of the mark or the index price has neither, where Binance sends zeros.
 */
internal fun BinanceKline.toCandle(
    market: VenueMarket,
    interval: CandleInterval,
    series: BinanceKlineSeries,
): Candle {
  val startAt = Instant.fromEpochMilliseconds(openTime)
  if (openTime % interval.length.inWholeMilliseconds != 0L)
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE,
          "A candle for ${market.instrument.name()} starts at $startAt, where no " +
              "$interval candle can start")
  val traded = series == BinanceKlineSeries.TRADED
  val details = market.contractDetails
  val sizedIn = details.contractSizeAsset
  val other = with(market.instrument) { if (sizedIn == base) quote else base }
  return Candle(
      startAt = startAt,
      endAt = startAt + interval.length,
      open = open,
      high = high,
      low = low,
      close = close,
      volume =
          volume?.takeIf { traded }?.let { AssetValue(sizedIn, it.multiply(details.contractSize)) },
      turnover = otherVolume?.takeIf { traded }?.let { AssetValue(other, it) },
  )
}

/**
 * The rate a perpetual was funded at, and the price the funding was charged on, which is the mark.
 * Binance's funding history does not say how long the period was.
 */
internal fun BinanceFundingRate.toFundingPeriod(): FundingPeriod {
  val mark = markPrice?.takeIf { it.signum() > 0 }
  return FundingPeriod(
      fundingTime = Instant.fromEpochMilliseconds(fundingTime),
      rate = fundingRate,
      settlementPrice = mark,
      settlementPriceKind = mark?.let { PriceKind.MARK },
  )
}
