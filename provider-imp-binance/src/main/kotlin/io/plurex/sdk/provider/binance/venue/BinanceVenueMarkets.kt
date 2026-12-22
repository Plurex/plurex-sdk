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
 * The most markets one stream takes. Binance takes 1024 streams on a connection, which is more than
 * a stream can be opened with: a stream reads each market's state once as it opens, to send its
 * reset, and a book read to [BINANCE_BOOK_READ_DEPTH] levels is 50 of the 6000 weight an address
 * has in a minute on spot, and 20 of the 2400 that USDⓈ-M and COIN-M share. Fifty markets is under
 * half of either, which leaves the address its other calls.
 */
internal const val BINANCE_MARKETS_PER_STREAM = 50

/** One stream group for each product, since a stream is a connection to one product's endpoint. */
internal val BINANCE_STREAM_GROUPS =
    BinanceProduct.entries.map { StreamGroup(it.name, BINANCE_MARKETS_PER_STREAM) }

/**
 * How deep a book is read, and how deep the book a stream starts from: the most a futures API
 * reads.
 */
internal const val BINANCE_BOOK_READ_DEPTH = 1000

/**
 * How deep a book is followed. Binance sends every change to a book but reads a book only to a
 * depth, so a stream knows the levels it read and those that changed since, and not what rests
 * beyond: a tenth of what is read is followed, and is whole until the price has moved through the
 * rest.
 */
internal const val BINANCE_BOOK_STREAM_DEPTH = 100

/** The intervals Binance has candles of, read and pushed, that the model names. */
internal val BINANCE_CANDLE_INTERVALS = CandleInterval.entries.toList()

/**
 * Binance's markets as a venue lists them, from the exchange information of its three APIs: spot,
 * the perpetuals of USDⓈ-M and COIN-M, and their dated futures. A market is listed whatever its
 * status: those trading, those not yet open, and those Binance has stopped and still describes.
 */
internal class BinanceVenueMarkets(
    private val client: BinanceMarketDataApi,
    private val clock: Clock = Clock.System,
    private val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
) {

  /**
   * Every market Binance lists that an instrument can name. A symbol with no price or quantity step
   * to quote on, or that says nothing of what its contract settles in, is left out.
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
 * Whether a market is trading, from Binance's word for it. A contract Binance is delivering or
 * settling is settling until the time it gives for its delivery has passed, and is gone after:
 * Binance goes on listing a contract it has settled, a perpetual it has removed among them, under
 * the same word. Every other word is kept as Binance's own, a break in spot's trading among them,
 * which Binance says of a pair it has paused and of one it has removed alike, and none is read as
 * trading.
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
 * The venue's market of a symbol of [product], or null for one that cannot be named or has no grid
 * to quote on. Its increments and contract details are those of the host's market of the same
 * instrument. [funding] is what Binance says of how the symbol is funded, where it says.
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
 * How a perpetual is funded now. Binance states the terms only of a perpetual it has set apart from
 * its default, so one it does not name has no term stated, though it is funded.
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
 * The best bid and ask is read as Binance gives it. It is streamed as the top of the partial book
 * Binance pushes, which is made here from something Binance has, and so is said to be emulated:
 * Binance's own stream of it sends every change, thousands a second for a few busy contracts.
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

/** Binance's statistics cover the 24 hours up to now. */
internal val BINANCE_STATISTICS_WINDOW = StatisticsWindow.Rolling(24.hours)

private val FUTURES_STATISTICS_FIELDS =
    listOf(
        StatisticsField.OPEN,
        StatisticsField.HIGH,
        StatisticsField.LOW,
        StatisticsField.VOLUME_BASE,
        StatisticsField.VOLUME_QUOTE,
    )

/** Spot alone says what the last trade before the window was at. */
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

/** Candles that are listed and pushed, at every interval. */
private val FOLLOWED_CANDLES =
    CandleSeriesSpec(
        listByInstrument = NEWEST_FIRST,
        listByInstrumentBefore = NEWEST_FIRST,
        supportedListIntervals = BINANCE_CANDLE_INTERVALS,
        subscribeSource = NATIVE,
        supportedSubscribeIntervals = BINANCE_CANDLE_INTERVALS,
    )

/** Candles that are listed and that no documented stream pushes. */
private val LISTED_CANDLES =
    CandleSeriesSpec(
        listByInstrument = NEWEST_FIRST,
        listByInstrumentBefore = NEWEST_FIRST,
        supportedListIntervals = BINANCE_CANDLE_INTERVALS,
    )

/** Binance reads open interest, in contracts, and has no stream of it. */
private val OPEN_INTEREST = OpenInterestSpec(OpenInterestUnit.CONTRACTS, getSource = NATIVE)

private val FUNDING_PERIODS = FundingPeriodsSpec(listByInstrument = NEWEST_FIRST)

/**
 * What a market of [type] on [product] has, all of it Binance's own but the stream of its best bid
 * and ask, which is made from Binance's partial book.
 * - A spot market has a book, a best bid and ask, trades, the traded price, statistics and candles
 *   of its trades. Binance reports no mark, index, funding or open interest of spot.
 * - A perpetual has those, and the mark and the index price with candles of each, the funding
 *   indicated for it, its open interest, which is read and not pushed, and the rates it was funded
 *   at.
 * - A dated future has what a perpetual has but funding.
 *
 * Candles of the mark and of the index price are pushed on COIN-M; USDⓈ-M documents no stream of
 * either, so there they are listed alone.
 *
 * A market Binance is not trading now ([served] false) has only what outlives it: the rates a
 * perpetual was funded at.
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

/** The product a market is of, which its stream group is named for. */
internal val VenueMarket.product: BinanceProduct
  get() = BinanceProduct.valueOf(streamGroup)
