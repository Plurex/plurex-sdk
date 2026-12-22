package io.plurex.sdk.provider.bybit.venue

import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.Instrument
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
import io.plurex.sdk.execution.venue.StreamGroup
import io.plurex.sdk.execution.venue.TradesSpec
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketData
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitInstrument
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5InstrumentStatus
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.host.markets.contractDetails
import java.time.Instant as JavaInstant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.minutes

/** The products whose markets the venue lists. Each has a public stream of its own. */
internal val BYBIT_VENUE_PRODUCTS =
    listOf(BybitProductType.spot, BybitProductType.linear, BybitProductType.inverse)

/**
 * One stream group for each product, since a public stream is a connection to one product's
 * endpoint. Bybit documents no most to the markets of a connection, only a most to the length of
 * what one subscribes to, which a stream is held to when it is opened: [requireTopicsFit].
 */
internal val BYBIT_STREAM_GROUPS = BYBIT_VENUE_PRODUCTS.map { StreamGroup(it.name) }

/** How deep a book is read: the most Bybit reads a spot book to, taken for every product. */
internal const val BYBIT_BOOK_READ_DEPTH = 200

/** How deep a book is followed: the depth of Bybit's `orderbook.50` topic. */
internal const val BYBIT_BOOK_STREAM_DEPTH = 50

/** The intervals Bybit has candles of, read and pushed, that the model names. */
internal val BYBIT_CANDLE_INTERVALS = CandleInterval.entries.toList()

/**
 * Bybit's markets as a venue lists them, from its instruments info: spot, the linear and inverse
 * perpetuals, and the linear and inverse dated futures. A market is listed whatever its status:
 * those trading or not yet open, those in their pre-market, those being delivered, and those Bybit
 * has closed and still describes.
 */
internal class BybitVenueMarkets(private val client: BybitV5MarketDataApi) {

  /**
   * Every market Bybit lists that an instrument can name. Bybit lists a product's markets by
   * status, so each status is asked for, and a market it gives twice is taken as it was first
   * given. An option, and an entry with no increment or no delivery date to name it by, is left
   * out.
   *
   * The products are asked for at once, and each one's statuses in turn. An HTTP client sends five
   * requests to an exchange at a time and queues the rest, so nine at once would hold up an order
   * sent on the same client.
   */
  suspend fun load(): List<VenueMarket> =
      BYBIT_VENUE_PRODUCTS.allAtOnce { product ->
            // Spot has one listing, of what is trading, whatever status is asked for.
            val statuses = if (product == BybitProductType.spot) listOf(null) else LISTED_STATUSES
            statuses
                .flatMap { client.getInstruments(product, it) }
                .distinctBy { it.symbol }
                .mapNotNull { it.toVenueMarket(product) }
          }
          .flatten()
          .distinctBy { it.instrument }

  private companion object {
    /** No status is Bybit's own listing: what is trading, and what is not yet open. */
    val LISTED_STATUSES =
        listOf(
            null,
            BybitV5InstrumentStatus.PreLaunch,
            BybitV5InstrumentStatus.Delivering,
            BybitV5InstrumentStatus.Closed,
        )
  }
}

/**
 * Whether a market is trading, from Bybit's word for it. A dated contract that is being delivered
 * is settling, and a market Bybit has closed is delisted. Every other word is kept as Bybit's own,
 * the pre-market's among them, and none is read as trading.
 */
internal fun bybitVenueStatus(word: String?): VenueMarketStatus =
    when (word) {
      BybitV5InstrumentStatus.Trading -> VenueMarketStatus.Trading
      BybitV5InstrumentStatus.Delivering -> VenueMarketStatus.Settling
      BybitV5InstrumentStatus.Closed -> VenueMarketStatus.Delisted
      else -> VenueMarketStatus.Other(word?.takeIf { it.isNotBlank() } ?: "not given")
    }

/** The instrument an entry of [product] lists, or null for one no instrument names. */
internal fun BybitInstrument.toVenueInstrument(product: BybitProductType): Instrument? {
  fun expiry(): LocalDate? =
      deliveryTime
          ?.takeIf { it > 0 }
          ?.let { JavaInstant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate() }
  return when (product) {
    BybitProductType.spot -> Instrument.Spot(baseCoin, quoteCoin)
    BybitProductType.linear ->
        when (contractType) {
          BybitContractType.LinearPerpetual -> Instrument.Perp(baseCoin, quoteCoin)
          BybitContractType.LinearFutures ->
              expiry()?.let { Instrument.Future(baseCoin, quoteCoin, it) }
          else -> null
        }
    BybitProductType.inverse ->
        when (contractType) {
          BybitContractType.InversePerpetual -> Instrument.PerpInv(baseCoin, quoteCoin)
          BybitContractType.InverseFutures ->
              expiry()?.let { Instrument.FutureInv(baseCoin, quoteCoin, it) }
          else -> null
        }
    BybitProductType.option -> null
  }
}

/**
 * The venue's market of an entry of [product], or null for one that cannot be named or has no grid
 * to quote on. Its increments and contract details are those of the host's market of the same
 * instrument.
 */
internal fun BybitInstrument.toVenueMarket(product: BybitProductType): VenueMarket? {
  val instrument = toVenueInstrument(product) ?: return null
  val spot = product == BybitProductType.spot
  val sizeIncrement =
      (if (spot) lotSizeFilter.basePrecision ?: lotSizeFilter.qtyStep else lotSizeFilter.qtyStep)
          ?: return null
  if (sizeIncrement.signum() <= 0 || priceFilter.tickSize.signum() <= 0) return null
  if (!spot && settleCoin.isNullOrBlank()) return null
  val status = bybitVenueStatus(this.status)
  val perpetual =
      instrument.type == InstrumentType.PERP || instrument.type == InstrumentType.PERP_INV
  return VenueMarket(
      instrument = instrument,
      symbol = symbol,
      contractDetails = contractDetails(product),
      status = status,
      increments = MarketIncrements(price = priceFilter.tickSize, size = sizeIncrement),
      fundingTerms = if (perpetual) fundingTerms() else null,
      streamGroup = product.name,
      data = bybitMarketData(instrument.type, served = isServed()),
  )
}

/**
 * Whether Bybit serves the market's data now: it does of a market that is trading and of one in its
 * pre-market, and has none of one it has closed. Of any other status it is not known, and the
 * market is taken as one it does not serve.
 */
private fun BybitInstrument.isServed(): Boolean =
    status == BybitV5InstrumentStatus.Trading || status == BybitV5InstrumentStatus.PreLaunch

/**
 * How a perpetual is funded now. Bybit gives the interval in minutes and both limits of the rate,
 * and gives each as zero where it has none.
 */
private fun BybitInstrument.fundingTerms(): FundingTerms =
    FundingTerms(
        interval = fundingInterval?.takeIf { it > 0 }?.minutes,
        rateCap = upperFundingRate?.takeIf { it.signum() != 0 },
        rateFloor = lowerFundingRate?.takeIf { it.signum() != 0 },
    )

private val NATIVE = DataSource.NATIVE
private val NEWEST_FIRST =
    CursorQueryCapability(supported = true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

private val BOOK =
    OrderBookL2Spec(
        getSource = NATIVE,
        getDepth = BYBIT_BOOK_READ_DEPTH,
        subscribeSource = NATIVE,
        subscribeDepth = BYBIT_BOOK_STREAM_DEPTH,
    )

/** Bybit has a book of one level, read and pushed, with the size at each side. */
private val TOP = OrderBookL1Spec(getSource = NATIVE, subscribeSource = NATIVE)

private val TRADES =
    TradesSpec(
        getSource = NATIVE,
        subscribeSource = NATIVE,
        supportsTakerSide = true,
        supportsTradeId = true,
    )

private val PRICE = PriceSpec(getSource = NATIVE, subscribeSource = NATIVE)

private val STATISTICS =
    StatisticsSpec(
        window = BYBIT_STATISTICS_WINDOW,
        supportedFields =
            listOf(
                StatisticsField.OPEN,
                StatisticsField.HIGH,
                StatisticsField.LOW,
                StatisticsField.VOLUME_BASE,
                StatisticsField.VOLUME_QUOTE,
            ),
        getSource = NATIVE,
        subscribeSource = NATIVE,
    )

/** Candles of trades are listed and pushed, at every interval. */
private val TRADED_CANDLES =
    CandleSeriesSpec(
        listByInstrument = NEWEST_FIRST,
        listByInstrumentBefore = NEWEST_FIRST,
        supportedListIntervals = BYBIT_CANDLE_INTERVALS,
        subscribeSource = NATIVE,
        supportedSubscribeIntervals = BYBIT_CANDLE_INTERVALS,
    )

/**
 * Candles of the mark and of the index price are listed, and Bybit has no topic that pushes them.
 */
private val PRICE_CANDLES =
    CandleSeriesSpec(
        listByInstrument = NEWEST_FIRST,
        listByInstrumentBefore = NEWEST_FIRST,
        supportedListIntervals = BYBIT_CANDLE_INTERVALS,
    )

private val OPEN_INTEREST =
    OpenInterestSpec(OpenInterestUnit.CONTRACTS, getSource = NATIVE, subscribeSource = NATIVE)

private val FUNDING_PERIODS = FundingPeriodsSpec(listByInstrument = NEWEST_FIRST)

/**
 * What a market of [type] has, all of it Bybit's own and none of it made here.
 * - A spot market has a book, a best bid and ask, trades, the traded price, statistics and candles
 *   of its trades. Bybit reports no mark, index, funding or open interest of spot.
 * - A perpetual has those, and the mark and the index price with candles of each, the funding
 *   indicated for it, its open interest, and the rates it was funded at.
 * - A dated future has what a perpetual has but funding, and no candles of its index price.
 *
 * A market Bybit does not serve now ([served] false) has only what outlives it: the rates a
 * perpetual was funded at.
 */
internal fun bybitMarketData(type: InstrumentType, served: Boolean): VenueMarketData {
  val perpetual = type == InstrumentType.PERP || type == InstrumentType.PERP_INV
  if (!served) return VenueMarketData(fundingPeriods = FUNDING_PERIODS.takeIf { perpetual })
  return when (type) {
    InstrumentType.SPOT ->
        VenueMarketData(
            orderBookL2 = BOOK,
            orderBookL1 = TOP,
            trades = TRADES,
            prices = PricesSpec(traded = PRICE),
            statistics = STATISTICS,
            candles = CandlesSpec(traded = TRADED_CANDLES),
        )
    InstrumentType.PERP,
    InstrumentType.PERP_INV ->
        VenueMarketData(
            orderBookL2 = BOOK,
            orderBookL1 = TOP,
            trades = TRADES,
            prices = PricesSpec(traded = PRICE, mark = PRICE, index = PRICE),
            statistics = STATISTICS,
            indicativeFunding = IndicativeFundingSpec(getSource = NATIVE, subscribeSource = NATIVE),
            openInterest = OPEN_INTEREST,
            candles =
                CandlesSpec(traded = TRADED_CANDLES, mark = PRICE_CANDLES, index = PRICE_CANDLES),
            fundingPeriods = FUNDING_PERIODS,
        )
    InstrumentType.FUTURE,
    InstrumentType.FUTURE_INV ->
        VenueMarketData(
            orderBookL2 = BOOK,
            orderBookL1 = TOP,
            trades = TRADES,
            prices = PricesSpec(traded = PRICE, mark = PRICE, index = PRICE),
            statistics = STATISTICS,
            openInterest = OPEN_INTEREST,
            candles = CandlesSpec(traded = TRADED_CANDLES, mark = PRICE_CANDLES),
        )
    InstrumentType.OPTION -> VenueMarketData()
  }
}
