package io.plurex.sdk.provider.valr.venue

import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandleSeriesSpec
import io.plurex.sdk.execution.venue.CandlesSpec
import io.plurex.sdk.execution.venue.DataSource
import io.plurex.sdk.execution.venue.FundingPeriodsSpec
import io.plurex.sdk.execution.venue.FundingTerms
import io.plurex.sdk.execution.venue.IndicativeFundingSpec
import io.plurex.sdk.execution.venue.MarketIncrements
import io.plurex.sdk.execution.venue.OpenInterestSpec
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.OrderBookL1Spec
import io.plurex.sdk.execution.venue.OrderBookL2Spec
import io.plurex.sdk.execution.venue.PriceSpec
import io.plurex.sdk.execution.venue.PricesSpec
import io.plurex.sdk.execution.venue.StatisticsField
import io.plurex.sdk.execution.venue.StatisticsSpec
import io.plurex.sdk.execution.venue.StatisticsWindow
import io.plurex.sdk.execution.venue.TradesSpec
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketData
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.provider.valr.client.ValrCurrencyPair
import io.plurex.sdk.provider.valr.client.ValrMarketDataApi
import io.plurex.sdk.provider.valr.toInstrument
import java.math.BigDecimal
import kotlin.time.Duration.Companion.hours

/** The only stream group. VALR's trade socket can carry any of its markets together. */
internal const val VALR_STREAM_GROUP = "trade"

/**
 * The number of levels on each side of a book from VALR's socket. The REST routes return one more.
 */
internal const val VALR_BOOK_DEPTH = 40

/** The period of VALR's market summary, which is the last 24 hours. */
internal val VALR_STATISTICS_WINDOW = StatisticsWindow.Rolling(24.hours)

/** The candle intervals that VALR lists, with the number of seconds that VALR names each by. */
internal val VALR_CANDLE_SECONDS: Map<CandleInterval, Int> =
    mapOf(
        CandleInterval.MINUTE_1 to 60,
        CandleInterval.MINUTE_5 to 300,
        CandleInterval.MINUTE_15 to 900,
        CandleInterval.MINUTE_30 to 1800,
        CandleInterval.HOUR_1 to 3600,
        CandleInterval.HOUR_6 to 21600,
        CandleInterval.DAY_1 to 86400,
    )

/**
 * VALR's funding terms for a perpetual. Funding is applied every hour, at no more than one percent
 * of the position value. VALR publishes no lower limit.
 */
private val FUNDING_TERMS = FundingTerms(interval = 1.hours, rateCap = BigDecimal("0.01"))

/**
 * The markets that the venue lists: every spot and perpetual pair of VALR, trading or not, with the
 * data that VALR reports for it.
 *
 * For each pair, VALR reports only whether it is active and which order types it takes. A pair is
 * trading if it is active and takes more than one order type, which is also when the host trades
 * it. Any other state is reported in VALR's own terms, and does not count as trading.
 */
internal class ValrVenueMarkets(private val client: ValrMarketDataApi) {

  suspend fun load(): List<VenueMarket> {
    val pairs = client.currencyPairs()
    val orderTypes = client.orderTypes().associate { it.currencyPair to it.orderTypes }
    val summarised = client.marketSummary().map { it.currencyPair }.toSet()
    val funded = client.futuresInfo().map { it.currencyPair }.toSet()
    return pairs.mapNotNull { pair ->
      pair.toInstrument()?.let { instrument ->
        pair.toVenueMarket(
            instrument,
            orderTypes = orderTypes[pair.symbol].orEmpty(),
            summarised = pair.symbol in summarised,
            funded = pair.symbol in funded)
      }
    }
  }
}

/**
 * Converts a pair to a venue market. [summarised] is whether VALR has a market summary for it,
 * which holds its prices and statistics. [funded] is whether VALR currently funds it.
 */
private fun ValrCurrencyPair.toVenueMarket(
    instrument: Instrument,
    orderTypes: List<String>,
    summarised: Boolean,
    funded: Boolean,
): VenueMarket {
  val isPerp = instrument.type == InstrumentType.PERP
  return VenueMarket(
      instrument = instrument,
      symbol = symbol,
      contractDetails =
          if (isPerp)
          // VALR's perpetuals are sized in the base asset and settle in the quote asset.
          ContractDetails(
                  contractType = ContractType.LINEAR,
                  settlementAsset = quoteCurrency,
                  contractSize = BigDecimal.ONE,
                  contractSizeAsset = baseCurrency,
              )
          else
              ContractDetails(
                  contractType = ContractType.SPOT,
                  settlementAsset = null,
                  contractSize = BigDecimal.ONE,
                  contractSizeAsset = baseCurrency,
              ),
      status = status(orderTypes),
      increments =
          MarketIncrements(
              price = tickSize, size = BigDecimal.ONE.movePointLeft(baseDecimalPlaces)),
      fundingTerms = if (isPerp) FUNDING_TERMS else null,
      streamGroup = VALR_STREAM_GROUP,
      data = data(isPerp, summarised, funded),
  )
}

private fun ValrCurrencyPair.status(orderTypes: List<String>): VenueMarketStatus =
    when {
      !active -> VenueMarketStatus.Other("inactive")
      orderTypes.size > 1 -> VenueMarketStatus.Trading
      orderTypes.isEmpty() -> VenueMarketStatus.Other("active, no order types")
      else -> VenueMarketStatus.Other("active, order types: ${orderTypes.joinToString()}")
    }

/**
 * The market data that VALR has for the pair.
 * - An active pair has a book and trades, for reads and streams.
 * - A pair with a market summary has its last traded price, mark price and statistics, and candles
 *   of its mark price.
 * - Every pair has candles of its trades, even if it is no longer active.
 * - A perpetual has its past funding rates. While it is funded, it also has indicative funding and
 *   open interest, which VALR does not stream.
 */
private fun ValrCurrencyPair.data(
    isPerp: Boolean,
    summarised: Boolean,
    funded: Boolean
): VenueMarketData {
  val native = PriceSpec(getSource = DataSource.NATIVE, subscribeSource = DataSource.NATIVE)
  val intervals = VALR_CANDLE_SECONDS.keys.toList()
  return VenueMarketData(
      orderBookL2 =
          if (active)
              OrderBookL2Spec(
                  getSource = DataSource.NATIVE,
                  getDepth = VALR_BOOK_DEPTH,
                  subscribeSource = DataSource.NATIVE,
                  subscribeDepth = VALR_BOOK_DEPTH)
          else null,
      // VALR has no best bid and ask with sizes, so these come from the top of the book.
      orderBookL1 =
          if (active)
              OrderBookL1Spec(
                  getSource = DataSource.EMULATED, subscribeSource = DataSource.EMULATED)
          else null,
      trades =
          if (active)
              TradesSpec(
                  getSource = DataSource.NATIVE,
                  subscribeSource = DataSource.NATIVE,
                  supportsTakerSide = true,
                  supportsTradeId = true)
          else null,
      prices = if (summarised) PricesSpec(traded = native, mark = native) else PricesSpec(),
      statistics =
          if (summarised)
              StatisticsSpec(
                  window = VALR_STATISTICS_WINDOW,
                  supportedFields = VALR_STATISTICS_FIELDS,
                  getSource = DataSource.NATIVE,
                  subscribeSource = DataSource.NATIVE)
          else null,
      indicativeFunding =
          if (funded) IndicativeFundingSpec(getSource = DataSource.NATIVE) else null,
      openInterest =
          if (funded)
              OpenInterestSpec(unit = OpenInterestUnit.BASE_ASSET, getSource = DataSource.NATIVE)
          else null,
      candles =
          CandlesSpec(
              traded =
                  CandleSeriesSpec(
                      listByInstrument = NEWEST_FIRST,
                      listByInstrumentBefore = NEWEST_FIRST,
                      supportedListIntervals = intervals,
                      // VALR streams a candle only once it is complete, so the forming candle is
                      // built from the pair's trades.
                      subscribeSource = if (active) DataSource.EMULATED else null,
                      supportedSubscribeIntervals = if (active) intervals else emptyList()),
              mark =
                  if (summarised)
                      CandleSeriesSpec(
                          listByInstrument = NEWEST_FIRST,
                          listByInstrumentBefore = NEWEST_FIRST,
                          supportedListIntervals = intervals)
                  else null),
      fundingPeriods = if (isPerp) FundingPeriodsSpec(listByInstrument = NEWEST_FIRST) else null,
  )
}

/** The daily fields in VALR's market summary. Its previous close is the price a day ago. */
internal val VALR_STATISTICS_FIELDS =
    listOf(
        StatisticsField.HIGH,
        StatisticsField.LOW,
        StatisticsField.PREVIOUS_CLOSE,
        StatisticsField.VOLUME_BASE,
        StatisticsField.VOLUME_QUOTE,
    )

private val NEWEST_FIRST =
    CursorQueryCapability(
        supported = true, defaultOrdering = CursorResultOrdering.REVERSE_CHRONOLOGICAL)
