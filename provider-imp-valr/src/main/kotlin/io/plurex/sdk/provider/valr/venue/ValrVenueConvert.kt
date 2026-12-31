package io.plurex.sdk.provider.valr.venue

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.FundingPeriod
import io.plurex.sdk.execution.venue.IndicativeFunding
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OpenInterest
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.Price
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.provider.valr.client.ValrBucket
import io.plurex.sdk.provider.valr.client.ValrFundingRate
import io.plurex.sdk.provider.valr.client.ValrFuturesInfo
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import io.plurex.sdk.provider.valr.client.ValrOrderBook
import io.plurex.sdk.provider.valr.client.ValrOrderBookLevel
import io.plurex.sdk.provider.valr.client.ValrTrade
import io.plurex.sdk.provider.valr.client.valrError
import java.math.BigDecimal
import kotlin.time.Instant

/*
 * Converts VALR's market data into the venue's model. Each value has the time when the plugin
 * received it, and VALR's own time if VALR gives one.
 */

/** Parses a time from VALR, in ISO-8601. A time that cannot be read is an upstream failure. */
internal fun valrTime(text: String): Instant =
    try {
      Instant.parse(text)
    } catch (e: IllegalArgumentException) {
      throw valrError(
          ErrorCodes.UPSTREAM_FAILURE,
          "VALR sent the time '$text', which cannot be read",
          cause = e)
    }

/**
 * The book, cut to the depth that the venue declares. Bids go from the highest price down and asks
 * from the lowest price up. Its time is when VALR says the book last changed.
 */
internal fun ValrOrderBook.toOrderBookL2(receivedAt: Instant): OrderBookL2 =
    OrderBookL2(
        bids = bids.map { it.toLevel() }.sortedByDescending { it.price }.take(VALR_BOOK_DEPTH),
        asks = asks.map { it.toLevel() }.sortedBy { it.price }.take(VALR_BOOK_DEPTH),
        observedAt = lastChange?.let { valrTime(it) },
        receivedAt = receivedAt)

private fun ValrOrderBookLevel.toLevel() = OrderBookLevel(price = price, size = quantity)

/** The trade, with VALR's ID and the taker's side. Throws if VALR gives no ID or no known side. */
internal fun ValrTrade.toTrade(receivedAt: Instant): Trade =
    Trade(
        id =
            id?.takeIf { it.isNotBlank() }
                ?: throw valrError(
                    ErrorCodes.UPSTREAM_FAILURE, "VALR gave a trade of $currencyPair no ID"),
        price = price,
        size = quantity,
        takerSide =
            when (takerSide?.lowercase()) {
              "buy" -> OrderSide.BUY
              "sell" -> OrderSide.SELL
              else ->
                  throw valrError(
                      ErrorCodes.UPSTREAM_FAILURE,
                      "VALR reported a trade of $currencyPair with an unknown taker side: " +
                          "$takerSide")
            },
        observedAt = valrTime(tradedAt),
        receivedAt = receivedAt)

/** VALR sends zero for a price that it does not have. That is read as none. */
private fun BigDecimal?.orNoPrice(): BigDecimal? = this?.takeIf { it.signum() > 0 }

/**
 * The pair's last traded price or mark price, at the time of VALR's summary. VALR reports no index
 * price.
 */
internal fun ValrMarketSummary.toPrice(kind: PriceKind, receivedAt: Instant): Price =
    Price(
        kind = kind,
        price =
            when (kind) {
              PriceKind.TRADED -> lastTradedPrice
              PriceKind.MARK -> markPrice
              PriceKind.INDEX -> null
            }.orNoPrice(),
        observedAt = created?.let { valrTime(it) },
        receivedAt = receivedAt)

/**
 * The pair's statistics for the 24 hours before VALR's summary. VALR's previous close is the price
 * a day before. It is reported as the previous close and not as the open.
 */
internal fun ValrMarketSummary.toMarketStatistics(receivedAt: Instant): MarketStatistics =
    MarketStatistics(
        window = VALR_STATISTICS_WINDOW,
        high = highPrice.orNoPrice(),
        low = lowPrice.orNoPrice(),
        previousClose = previousClosePrice.orNoPrice(),
        volumeBase = baseVolume,
        volumeQuote = quoteVolume,
        observedAt = created?.let { valrTime(it) },
        receivedAt = receivedAt)

/** VALR's estimate of the perpetual's next funding rate. VALR gives no time for the estimate. */
internal fun ValrFuturesInfo.toIndicativeFunding(receivedAt: Instant): IndicativeFunding =
    IndicativeFunding(
        rate = estimatedFundingRate,
        nextFundingTime = nextFundingRun?.let { Instant.fromEpochMilliseconds(it) },
        observedAt = null,
        receivedAt = receivedAt)

/**
 * The perpetual's open interest, which VALR counts in the base asset. VALR gives no time for it.
 */
internal fun ValrFuturesInfo.toOpenInterest(receivedAt: Instant): OpenInterest =
    OpenInterest(
        amount = openInterest,
        unit = OpenInterestUnit.BASE_ASSET,
        observedAt = null,
        receivedAt = receivedAt)

/**
 * The candle of [market], which is [interval] long. Its volume is in the base asset and its
 * turnover in the quote asset. A candle of the mark price has neither. Throws if the candle does
 * not start at a multiple of the interval.
 */
internal fun ValrBucket.toCandle(market: VenueMarket, interval: CandleInterval): Candle {
  val startAt = valrTime(startTime)
  val length = interval.length
  if (startAt.toEpochMilliseconds() % length.inWholeMilliseconds != 0L)
      throw valrError(
          ErrorCodes.UPSTREAM_FAILURE,
          "VALR gave a candle of ${market.symbol} that starts at $startTime, where no " +
              "candle of its interval can start")
  return Candle(
      startAt = startAt,
      endAt = startAt + length,
      open = open,
      high = high,
      low = low,
      close = close,
      volume = volume?.let { AssetValue(market.instrument.base, it) },
      turnover = quoteVolume?.let { AssetValue(market.instrument.quote, it) })
}

/**
 * The funding rate that VALR applied at the end of one hour. VALR reports neither the length of the
 * period nor a price with it.
 */
internal fun ValrFundingRate.toFundingPeriod(): FundingPeriod =
    FundingPeriod(fundingTime = valrTime(fundingTime), rate = fundingRate)
