package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.OrderSide
import java.math.BigDecimal
import kotlin.time.Duration
import kotlin.time.Instant

/*
 * What a venue reports about its markets. A read and a stream give it in the same form.
 *
 * Each value has two times. observedAt is the venue's own time for the value, or null when the
 * venue gives none. receivedAt is when the provider plugin received it.
 *
 * A value the venue does not report is null. Null never means zero, and a missing value is never
 * made up.
 */

/** The kind of a price. A price of one kind is never derived from another kind. */
enum class PriceKind {
  TRADED,
  MARK,
  INDEX,
}

enum class CandleInterval(val length: Duration) {
  MINUTE_1(Duration.parse("1m")),
  MINUTE_3(Duration.parse("3m")),
  MINUTE_5(Duration.parse("5m")),
  MINUTE_15(Duration.parse("15m")),
  MINUTE_30(Duration.parse("30m")),
  HOUR_1(Duration.parse("1h")),
  HOUR_2(Duration.parse("2h")),
  HOUR_4(Duration.parse("4h")),
  HOUR_6(Duration.parse("6h")),
  HOUR_12(Duration.parse("12h")),
  DAY_1(Duration.parse("1d")),
}

enum class OpenInterestUnit {
  CONTRACTS,
  BASE_ASSET,
  QUOTE_ASSET,
}

enum class StatisticsField {
  OPEN,
  HIGH,
  LOW,
  PREVIOUS_CLOSE,
  VOLUME_BASE,
  VOLUME_QUOTE,
}

/** The period that a venue's statistics cover. */
sealed interface StatisticsWindow {
  /** The period of this length that ends now. */
  data class Rolling(val length: Duration) : StatisticsWindow

  /** The calendar day so far, in the IANA [timeZone]. */
  data class CalendarDay(val timeZone: String) : StatisticsWindow
}

/** One price level of a book: a price, and the total size resting at it, in native contracts. */
data class OrderBookLevel(val price: BigDecimal, val size: BigDecimal)

/**
 * Levels of a market's book, by price.
 *
 * A read, or a stream's reset, carries the whole book to the market's declared depth: bids from the
 * highest price down, asks from the lowest up.
 *
 * A stream's update carries only the levels that changed, each with its new total size. A size of
 * zero removes the level. A level that the update does not name is unchanged.
 */
data class OrderBookL2(
    val bids: List<OrderBookLevel>,
    val asks: List<OrderBookLevel>,
    val observedAt: Instant?,
    val receivedAt: Instant,
)

/**
 * The best bid and the best ask, each with the total size at its price. Every message carries both.
 */
data class OrderBookL1(
    val bid: OrderBookLevel?,
    val ask: OrderBookLevel?,
    val observedAt: Instant?,
    val receivedAt: Instant,
)

/** One trade on a venue. [id] and [takerSide] are null when the venue does not give them. */
data class Trade(
    val id: String?,
    val price: BigDecimal,
    val size: BigDecimal,
    val takerSide: OrderSide?,
    /** When the trade happened, according to the venue. */
    val observedAt: Instant,
    val receivedAt: Instant,
)

/**
 * One price of a market, of one kind. [price] is null when the venue reports none at the moment.
 */
data class Price(
    val kind: PriceKind,
    val price: BigDecimal?,
    val observedAt: Instant?,
    val receivedAt: Instant,
)

/**
 * What a venue reports about a market over its statistics window. A field the venue does not give
 * is null.
 */
data class MarketStatistics(
    val window: StatisticsWindow,
    val open: BigDecimal? = null,
    val high: BigDecimal? = null,
    val low: BigDecimal? = null,
    val previousClose: BigDecimal? = null,
    val volumeBase: BigDecimal? = null,
    val volumeQuote: BigDecimal? = null,
    val observedAt: Instant?,
    val receivedAt: Instant,
)

/**
 * The funding rate a venue indicates for a perpetual's next funding: a forecast, which changes
 * until that funding happens. [rate] is a fraction of position value for one funding, positive when
 * longs pay shorts.
 */
data class IndicativeFunding(
    val rate: BigDecimal?,
    val nextFundingTime: Instant?,
    val observedAt: Instant?,
    val receivedAt: Instant,
)

data class OpenInterest(
    val amount: BigDecimal?,
    val unit: OpenInterestUnit,
    val observedAt: Instant?,
    val receivedAt: Instant,
)

/**
 * The open, high, low and close of a market's price over one interval, from [startAt] up to and not
 * including [endAt]. [volume] and [turnover] are null when the venue does not report them.
 */
data class Candle(
    val startAt: Instant,
    val endAt: Instant,
    val open: BigDecimal,
    val high: BigDecimal,
    val low: BigDecimal,
    val close: BigDecimal,
    val volume: AssetValue? = null,
    val turnover: AssetValue? = null,
)

/**
 * The funding rate that a venue finalized for a perpetual at [fundingTime], the end of the period.
 * [interval] and [settlementPrice] are null when the venue does not report them with the period.
 * [settlementPriceKind] says which kind of price [settlementPrice] is. It is null when the venue
 * does not say, or when there is no settlement price.
 */
data class FundingPeriod(
    val fundingTime: Instant,
    val rate: BigDecimal,
    val interval: Duration? = null,
    val settlementPrice: BigDecimal? = null,
    val settlementPriceKind: PriceKind? = null,
)

/** Which candles of a market to list. */
sealed interface CandlesQuery {
  val instrument: Instrument

  /** The newest candles. */
  data class ByInstrument(override val instrument: Instrument) : CandlesQuery

  /** The candles that end at or before [before]. */
  data class ByInstrumentBefore(override val instrument: Instrument, val before: Instant) :
      CandlesQuery
}

/**
 * One message of a venue's stream, for one market. For each market, a [Reset] comes first and
 * carries that market's whole state, and an [Update] carries each change after it. A [Reset] can
 * come again at any time, and replaces everything received before it for that market.
 *
 * For a book, an update has the levels that changed. For trades, a reset has the recent trades and
 * an update has the new ones, oldest first. For candles, a reset has the recent candles, oldest
 * first and ending with the one now forming. An update has that candle as it now is, or the next
 * one, which means the one before is complete. For every other kind of value, both messages carry
 * the whole value.
 */
sealed interface VenueStreamMessage<out T> {
  val instrument: Instrument
  val value: T

  data class Reset<out T>(override val instrument: Instrument, override val value: T) :
      VenueStreamMessage<T>

  data class Update<out T>(override val instrument: Instrument, override val value: T) :
      VenueStreamMessage<T>
}
