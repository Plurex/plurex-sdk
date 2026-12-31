package io.plurex.sdk.provider.binance.venue

import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.allAtOnce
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
import io.plurex.sdk.execution.venue.StreamGroup
import io.plurex.sdk.execution.venue.TradesSpec
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketData
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.provider.binance.client.BinanceFilterType
import io.plurex.sdk.provider.binance.client.BinanceFundingInfo
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import io.plurex.sdk.provider.binance.client.BinanceSymbolStatus
import io.plurex.sdk.provider.binance.contractDetails
import io.plurex.sdk.provider.binance.isPerpetual
import io.plurex.sdk.provider.binance.toInstrument
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * The most markets that one stream can have. Binance allows 1024 streams on a connection, but
 * request weight sets a lower limit, because a stream reads the state of each market when it opens.
 *
 * One book of [BINANCE_BOOK_READ_DEPTH] levels costs 50 of the 6000 weight that an IP address has
 * each minute on spot. It costs 20 of the 2400 that USDⓈ-M and COIN-M share. Fifty markets use less
 * than half of either limit, which leaves room for the address's other calls.
 */
internal const val BINANCE_MARKETS_PER_STREAM = 50

/** One stream group for each product, because each stream connects to one product's endpoint. */
internal val BINANCE_STREAM_GROUPS =
    BinanceProduct.entries.map { StreamGroup(it.name, BINANCE_MARKETS_PER_STREAM) }

/**
 * How many levels of a book are read, both for a single read and at the start of a stream. It is
 * the most that a futures API returns.
 */
internal const val BINANCE_BOOK_READ_DEPTH = 1000

/**
 * How many levels of a book a stream sends. Binance pushes every change to a book, but returns only
 * a limited number of levels when the book is read. A stream therefore knows the levels that it
 * read and those that have changed since, but not the rest. It sends a tenth of the levels that it
 * reads, so the book it sends stays complete until the price has moved through the others.
 */
internal const val BINANCE_BOOK_STREAM_DEPTH = 100

/** The candle intervals that both Binance and the SDK support, for reads and for streams. */
internal val BINANCE_CANDLE_INTERVALS = CandleInterval.entries.toList()

/**
 * The markets of the Binance venue, from the exchange information of the three APIs: spot, the
 * USDⓈ-M and COIN-M perpetuals, and their dated futures. Markets of every status are listed: those
 * that are trading, those that are not open yet, and those that have stopped but that Binance still
 * returns.
 */
internal class BinanceVenueMarkets(
    private val client: BinanceMarketDataApi,
    private val clock: Clock = Clock.System,
    private val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
) {

  /**
   * Loads every Binance market that an instrument can name. A symbol is left out if it has no price
   * step or no quantity step, or if Binance does not say what its contract settles in.
   */
  suspend fun load(): List<VenueMarket> {
    val now = clock.now()
    return BinanceProduct.entries
        .filter { it in products }
        .allAtOnce { product ->
          val funding =
              if (product == BinanceProduct.spot) emptyMap()
              else client.getFundingInfo(product).associateBy { it.symbol }
          client.getExchangeInfo(product).symbols.mapNotNull {
            it.toVenueMarket(product, funding[it.symbol], now)
          }
        }
        .flatten()
  }
}

/**
 * Converts Binance's status for a symbol to the venue's market status.
 *
 * `DELIVERING` and `SETTLING` become settling until the delivery time has passed, and delisted
 * after it. The time is needed because Binance keeps a contract in its listing with the same status
 * after it has settled. This includes perpetuals that it has removed.
 *
 * Any other status is kept as Binance's own word, and is never treated as trading. One of these is
 * spot's `BREAK`, which Binance uses both for a paused market and for a removed one.
 */
internal fun binanceVenueStatus(
    word: String?,
    deliveryDate: Long?,
    now: Instant
): VenueMarketStatus =
    when (word) {
      BinanceSymbolStatus.TRADING -> VenueMarketStatus.Trading
      BinanceSymbolStatus.DELIVERING,
      BinanceSymbolStatus.SETTLING ->
          if (deliveryDate != null && deliveryDate < now.toEpochMilliseconds())
              VenueMarketStatus.Delisted
          else VenueMarketStatus.Settling
      BinanceSymbolStatus.DELIVERED,
      BinanceSymbolStatus.CLOSE -> VenueMarketStatus.Delisted
      else -> VenueMarketStatus.Other(word?.takeIf { it.isNotBlank() } ?: "not given")
    }

/**
 * The venue's market for a symbol of [product]. It is null if no instrument can name the symbol, or
 * if it has no price or quantity step. Its increments and contract details are the same as in the
 * host's market for that instrument. [funding] is Binance's funding terms for the symbol, or null
 * if Binance does not list any.
 */
internal fun BinanceSymbol.toVenueMarket(
    product: BinanceProduct,
    funding: BinanceFundingInfo?,
    now: Instant,
): VenueMarket? {
  val instrument = toInstrument(product) ?: return null
  val details = contractDetails(product) ?: return null
  val tick = filter(BinanceFilterType.PRICE_FILTER)?.tickSize?.takeIf { it.signum() > 0 }
  val step = filter(BinanceFilterType.LOT_SIZE)?.stepSize?.takeIf { it.signum() > 0 }
  if (tick == null || step == null) return null
  return VenueMarket(
      instrument = instrument,
      symbol = symbol,
      contractDetails = details,
      status = binanceVenueStatus(state, deliveryDate, now),
      increments = MarketIncrements(price = tick, size = step),
      fundingTerms = if (instrument.isPerpetual()) funding.toFundingTerms() else null,
      streamGroup = product.name,
      data =
          binanceMarketData(
              product, instrument.type, served = state == BinanceSymbolStatus.TRADING),
  )
}

/**
 * The current funding terms of a perpetual. Binance lists terms only for perpetuals that differ
 * from its default. A perpetual that is not listed still has funding, but its terms are left empty.
 */
private fun BinanceFundingInfo?.toFundingTerms(): FundingTerms =
    if (this == null) FundingTerms()
    else
        FundingTerms(
            interval = fundingIntervalHours?.takeIf { it > 0 }?.hours,
            rateCap = adjustedFundingRateCap,
            rateFloor = adjustedFundingRateFloor,
        )

private val NATIVE = DataSource.NATIVE
private val NEWEST_FIRST =
    CursorQueryCapability(supported = true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

private val BOOK =
    OrderBookL2Spec(
        getSource = NATIVE,
        getDepth = BINANCE_BOOK_READ_DEPTH,
        subscribeSource = NATIVE,
        subscribeDepth = BINANCE_BOOK_STREAM_DEPTH,
    )

/**
 * A read of the best bid and ask comes directly from Binance. The stream takes it from the top of
 * the partial book that Binance pushes, so it is declared as emulated. Binance's own best bid and
 * ask stream is not used, because it sends every change, which can be thousands a second for a few
 * busy contracts.
 */
private val TOP = OrderBookL1Spec(getSource = NATIVE, subscribeSource = DataSource.EMULATED)

private val TRADES =
    TradesSpec(
        getSource = NATIVE,
        subscribeSource = NATIVE,
        supportsTakerSide = true,
        supportsTradeId = true,
    )

private val PRICE = PriceSpec(getSource = NATIVE, subscribeSource = NATIVE)

/** Binance's statistics cover the most recent 24 hours. */
internal val BINANCE_STATISTICS_WINDOW = StatisticsWindow.Rolling(24.hours)

private val FUTURES_STATISTICS_FIELDS =
    listOf(
        StatisticsField.OPEN,
        StatisticsField.HIGH,
        StatisticsField.LOW,
        StatisticsField.VOLUME_BASE,
        StatisticsField.VOLUME_QUOTE,
    )

/** Only spot sends the price of the last trade before the window. */
private fun statistics(product: BinanceProduct) =
    StatisticsSpec(
        window = BINANCE_STATISTICS_WINDOW,
        supportedFields =
            if (product == BinanceProduct.spot)
                FUTURES_STATISTICS_FIELDS + StatisticsField.PREVIOUS_CLOSE
            else FUTURES_STATISTICS_FIELDS,
        getSource = NATIVE,
        subscribeSource = NATIVE,
    )

/** Candles that can be listed and streamed, at every interval. */
private val FOLLOWED_CANDLES =
    CandleSeriesSpec(
        listByInstrument = NEWEST_FIRST,
        listByInstrumentBefore = NEWEST_FIRST,
        supportedListIntervals = BINANCE_CANDLE_INTERVALS,
        subscribeSource = NATIVE,
        supportedSubscribeIntervals = BINANCE_CANDLE_INTERVALS,
    )

/** Candles that can be listed, but for which Binance documents no stream. */
private val LISTED_CANDLES =
    CandleSeriesSpec(
        listByInstrument = NEWEST_FIRST,
        listByInstrumentBefore = NEWEST_FIRST,
        supportedListIntervals = BINANCE_CANDLE_INTERVALS,
    )

/** Open interest can be read, in contracts, but Binance has no stream of it. */
private val OPEN_INTEREST = OpenInterestSpec(OpenInterestUnit.CONTRACTS, getSource = NATIVE)

private val FUNDING_PERIODS = FundingPeriodsSpec(listByInstrument = NEWEST_FIRST)

/**
 * The data available for a market of [type] on [product]. All of it comes directly from Binance,
 * except the stream of the best bid and ask, which is taken from Binance's partial book.
 * - A spot market has a book, a best bid and ask, trades, the traded price, statistics and candles
 *   of its trades. Binance has no mark price, index price, funding or open interest for spot.
 * - A perpetual has all of those. It also has the mark and index prices, with candles of each, its
 *   indicative funding, its open interest and its past funding rates. Open interest can be read but
 *   not streamed.
 * - A dated future has the same data as a perpetual, except funding.
 *
 * Candles of the mark and index prices can be streamed only on COIN-M. USDⓈ-M documents no stream
 * for them, so there they can only be listed.
 *
 * If Binance is not currently trading the market ([served] is false), only the past funding rates
 * of a perpetual are available.
 */
internal fun binanceMarketData(
    product: BinanceProduct,
    type: InstrumentType,
    served: Boolean,
): VenueMarketData {
  val perpetual = type == InstrumentType.PERP || type == InstrumentType.PERP_INV
  if (!served) return VenueMarketData(fundingPeriods = FUNDING_PERIODS.takeIf { perpetual })
  if (product == BinanceProduct.spot)
      return VenueMarketData(
          orderBookL2 = BOOK,
          orderBookL1 = TOP,
          trades = TRADES,
          prices = PricesSpec(traded = PRICE),
          statistics = statistics(product),
          candles = CandlesSpec(traded = FOLLOWED_CANDLES),
      )
  val priceCandles = if (product == BinanceProduct.coinm) FOLLOWED_CANDLES else LISTED_CANDLES
  return VenueMarketData(
      orderBookL2 = BOOK,
      orderBookL1 = TOP,
      trades = TRADES,
      prices = PricesSpec(traded = PRICE, mark = PRICE, index = PRICE),
      statistics = statistics(product),
      indicativeFunding =
          IndicativeFundingSpec(getSource = NATIVE, subscribeSource = NATIVE).takeIf { perpetual },
      openInterest = OPEN_INTEREST,
      candles = CandlesSpec(traded = FOLLOWED_CANDLES, mark = priceCandles, index = priceCandles),
      fundingPeriods = FUNDING_PERIODS.takeIf { perpetual },
  )
}

/** The product of a market. A market's stream group has the name of its product. */
internal val VenueMarket.product: BinanceProduct
  get() = BinanceProduct.valueOf(streamGroup)
