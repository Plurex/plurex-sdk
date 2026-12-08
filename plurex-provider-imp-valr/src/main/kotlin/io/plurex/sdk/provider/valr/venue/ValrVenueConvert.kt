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
 * What VALR says of a market, as the venue's values. Each takes the time the provider plugin had
 * it, and keeps VALR's own time where VALR gives one.
 */

/** A time as VALR writes it, in ISO-8601. One that does not read is a failure of VALR's. */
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
 * The book to the depth the venue declares, bids from the highest price down and asks from the
 * lowest up. Its time is when VALR says it last changed.
 */
internal fun ValrOrderBook.toOrderBookL2(receivedAt: Instant): OrderBookL2 =
    OrderBookL2(
        bids = bids.map { it.toLevel() }.sortedByDescending { it.price }.take(VALR_BOOK_DEPTH),
        asks = asks.map { it.toLevel() }.sortedBy { it.price }.take(VALR_BOOK_DEPTH),
        observedAt = lastChange?.let { valrTime(it) },
        receivedAt = receivedAt)

private fun ValrOrderBookLevel.toLevel() = OrderBookLevel(price = price, size = quantity)

/**
 * The trade, with VALR's ID of it and the side that took. A trade VALR gives no ID of, or names no
 * taker of, cannot be told.
 */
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

/** VALR writes a price it does not have as zero, which is told as none. */
private fun BigDecimal?.orNoPrice(): BigDecimal? = this?.takeIf { it.signum() > 0 }

/**
 * The pair's last traded price or its mark price, as of when VALR made the summary. VALR reports no
 * index price.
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
 * The pair's day up to when VALR made the summary. VALR's previous close is the price a day before,
 * and is told as that and not as an open.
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

/** What VALR expects of the perpetual's next funding. VALR gives no time for it. */
internal fun ValrFuturesInfo.toIndicativeFunding(receivedAt: Instant): IndicativeFunding =
    IndicativeFunding(
        rate = estimatedFundingRate,
        nextFundingTime = nextFundingRun?.let { Instant.fromEpochMilliseconds(it) },
        observedAt = null,
        receivedAt = receivedAt)

/** The perpetual's open interest, which VALR counts in the base asset and gives no time for. */
internal fun ValrFuturesInfo.toOpenInterest(receivedAt: Instant): OpenInterest =
    OpenInterest(
        amount = openInterest,
        unit = OpenInterestUnit.BASE_ASSET,
        observedAt = null,
        receivedAt = receivedAt)

/**
 * The candle of [market], [interval] long. Its volume is in the base asset and its turnover in the
 * quote asset, where VALR gives them: a candle of the mark price has neither. A candle that does
 * not start on the interval is a failure of VALR's.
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
 * The rate VALR applied at the end of one hour. It reports neither the hour nor a price with it.
 */
internal fun ValrFundingRate.toFundingPeriod(): FundingPeriod =
    FundingPeriod(fundingTime = valrTime(fundingTime), rate = fundingRate)
