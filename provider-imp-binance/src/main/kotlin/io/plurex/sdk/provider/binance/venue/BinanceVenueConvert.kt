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
 * Converts Binance's market data to the venue's model. No value is invented: anything that Binance
 * does not report is null, and one kind of price is never used in place of another.
 */

internal fun millis(time: Long?): Instant? = time?.let { Instant.fromEpochMilliseconds(it) }

/**
 * Builds a book from Binance's levels, with bids sorted from the highest price and asks from the
 * lowest.
 */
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
 * Converts a book that was read. A futures product sends the time that the matching engine produced
 * the book, and the time that it was sent, which is used if the first is missing. Spot sends
 * neither.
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

/** If the buyer was the maker, the taker sold. If not, the taker bought. */
internal fun BinancePublicTrade.toTrade(receivedAt: Instant): Trade =
    Trade(
        id = id.toString(),
        price = price,
        size = qty,
        takerSide = if (isBuyerMaker) OrderSide.SELL else OrderSide.BUY,
        observedAt = Instant.fromEpochMilliseconds(time),
        receivedAt = receivedAt,
    )

/**
 * The price of the last trade. Its time is the end of the 24 hour window of the ticker it came
 * from.
 */
internal fun BinanceTicker.toTradedPrice(receivedAt: Instant): Price =
    Price(PriceKind.TRADED, lastPrice, millis(closeTime), receivedAt)

/**
 * The mark price or the index price. Binance does not send the traded price here, so for that kind
 * the price is null.
 */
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
 * Converts the 24 hour statistics. On COIN-M, Binance sends the volume in contracts and in the base
 * asset. The volume in the quote asset is the number of contracts multiplied by the contract size,
 * which is a fixed amount of the quote asset. On spot and USDⓈ-M, Binance sends the volume in both
 * assets.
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
 * The indicative funding for a perpetual's next funding time. Binance calls the rate
 * `lastFundingRate`, but it is the rate now being formed. A next funding time of zero means that
 * there is none.
 */
internal fun BinancePremiumIndex.toIndicativeFunding(receivedAt: Instant): IndicativeFunding =
    IndicativeFunding(
        rate = lastFundingRate,
        nextFundingTime = millis(nextFundingTime?.takeIf { it > 0 }),
        observedAt = millis(time),
        receivedAt = receivedAt,
    )

/**
 * Converts the open interest, which Binance sends in contracts. A contract is one unit of the base
 * asset on USDⓈ-M, and a fixed amount of the quote asset on COIN-M. The market's contract details
 * give its size.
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

/** Binance writes an interval as a number and a unit, such as `15m`, `4h` or `1d`. */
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
 * Converts a candle of [market] for one [interval] and one [series]. For candles of trades, the
 * volume is in the asset that the market's contracts are sized in, and the turnover is in the other
 * asset. On COIN-M, Binance sends the volume in contracts, each a fixed amount of the quote asset,
 * and the volume in the base asset as well. Candles of the mark or index price have neither.
 * Binance sends zeros for them.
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
 * Converts one past funding of a perpetual. The settlement price is the mark price that the funding
 * was calculated on. Binance's funding history does not include the length of the period.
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
