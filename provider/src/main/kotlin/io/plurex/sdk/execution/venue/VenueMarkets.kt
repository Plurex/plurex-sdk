package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.Instrument
import java.math.BigDecimal
import kotlin.time.Duration

/**
 * Where a market's read or stream comes from. A trading program uses both kinds the same way. An
 * emulated one is made by the venue's provider plugin from something the venue does have, which
 * determines it exactly: the best bid and ask from a book, a candle from trades.
 */
enum class DataSource {
  NATIVE,
  EMULATED,
}

/**
 * Whether a market is trading on its venue. A state the provider plugin does not know is [Other],
 * and must never be read as trading.
 */
sealed interface VenueMarketStatus {
  /** Orders are being matched. */
  data object Trading : VenueMarketStatus

  /** Matching has stopped and is expected to start again. */
  data object Paused : VenueMarketStatus

  /** A dated contract has stopped trading and is being settled. */
  data object Settling : VenueMarketStatus

  /** The market is gone, though the venue still lists it. */
  data object Delisted : VenueMarketStatus

  /** A state that is none of the others, as the venue names it. */
  data class Other(val nativeDescription: String) : VenueMarketStatus
}

/**
 * The increments a venue quotes a market in, for reading its book. They are not the rules an order
 * must follow.
 */
data class MarketIncrements(val price: BigDecimal, val size: BigDecimal)

/**
 * How a perpetual is funded, as its venue reports it now. Each field is null where the venue
 * publishes none. A rate is a fraction of position value for one funding, positive when longs pay
 * shorts.
 */
data class FundingTerms(
    val interval: Duration? = null,
    val rateCap: BigDecimal? = null,
    val rateFloor: BigDecimal? = null,
)

/**
 * A null source means the market does not have that read or stream. A null depth means the whole
 * book.
 */
data class OrderBookL2Spec(
    val getSource: DataSource? = null,
    val getDepth: Int? = null,
    val subscribeSource: DataSource? = null,
    val subscribeDepth: Int? = null,
)

data class OrderBookL1Spec(
    val getSource: DataSource? = null,
    val subscribeSource: DataSource? = null,
)

data class TradesSpec(
    val getSource: DataSource? = null,
    val subscribeSource: DataSource? = null,
    val supportsTakerSide: Boolean = false,
    val supportsTradeId: Boolean = false,
)

data class PriceSpec(val getSource: DataSource? = null, val subscribeSource: DataSource? = null)

/** The kinds of price a market has. A null kind is one the venue does not report for it. */
data class PricesSpec(
    val traded: PriceSpec? = null,
    val mark: PriceSpec? = null,
    val index: PriceSpec? = null,
) {
  fun of(kind: PriceKind): PriceSpec? =
      when (kind) {
        PriceKind.TRADED -> traded
        PriceKind.MARK -> mark
        PriceKind.INDEX -> index
      }
}

data class StatisticsSpec(
    val window: StatisticsWindow,
    val supportedFields: List<StatisticsField>,
    val getSource: DataSource? = null,
    val subscribeSource: DataSource? = null,
)

data class IndicativeFundingSpec(
    val getSource: DataSource? = null,
    val subscribeSource: DataSource? = null,
)

data class OpenInterestSpec(
    val unit: OpenInterestUnit,
    val getSource: DataSource? = null,
    val subscribeSource: DataSource? = null,
)

/** The candles of one price kind: what can be listed, and what can be followed. */
data class CandleSeriesSpec(
    val listByInstrument: CursorQueryCapability = CursorQueryCapability.NOT_SUPPORTED,
    val listByInstrumentBefore: CursorQueryCapability = CursorQueryCapability.NOT_SUPPORTED,
    val supportedListIntervals: List<CandleInterval> = emptyList(),
    val subscribeSource: DataSource? = null,
    val supportedSubscribeIntervals: List<CandleInterval> = emptyList(),
)

/** The kinds of price a market has candles of. A null kind is one the venue has no candles of. */
data class CandlesSpec(
    val traded: CandleSeriesSpec? = null,
    val mark: CandleSeriesSpec? = null,
    val index: CandleSeriesSpec? = null,
) {
  fun of(kind: PriceKind): CandleSeriesSpec? =
      when (kind) {
        PriceKind.TRADED -> traded
        PriceKind.MARK -> mark
        PriceKind.INDEX -> index
      }
}

data class FundingPeriodsSpec(val listByInstrument: CursorQueryCapability)

/**
 * Which reads and streams one market has, and on what terms. A null data type means the market does
 * not have it. No data type is certain to be on every market.
 */
data class VenueMarketData(
    val orderBookL2: OrderBookL2Spec? = null,
    val orderBookL1: OrderBookL1Spec? = null,
    val trades: TradesSpec? = null,
    val prices: PricesSpec = PricesSpec(),
    val statistics: StatisticsSpec? = null,
    val indicativeFunding: IndicativeFundingSpec? = null,
    val openInterest: OpenInterestSpec? = null,
    val candles: CandlesSpec = CandlesSpec(),
    val fundingPeriods: FundingPeriodsSpec? = null,
)

/**
 * A market of a venue: what trades there, and what the venue reports about it. How it can be traded
 * is described on the market of a host that trades it.
 */
data class VenueMarket(
    val instrument: Instrument,
    /** The venue's own name for the market. */
    val symbol: String,
    val contractDetails: ContractDetails,
    val status: VenueMarketStatus,
    val increments: MarketIncrements,
    /** Null on a market that is not a perpetual. */
    val fundingTerms: FundingTerms? = null,
    /** The [StreamGroup] this market is in. One stream takes markets of one group only. */
    val streamGroup: String,
    val data: VenueMarketData,
)
