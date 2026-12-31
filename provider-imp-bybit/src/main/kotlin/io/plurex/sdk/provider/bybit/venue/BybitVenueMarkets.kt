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

/** The products whose markets the venue lists. Each product has a separate public stream. */
internal val BYBIT_VENUE_PRODUCTS =
    listOf(BybitProductType.spot, BybitProductType.linear, BybitProductType.inverse)

/**
 * One stream group for each product, because a public stream connects to the endpoint of one
 * product. Bybit documents no limit on the number of markets on a connection. It limits only the
 * length of the subscription, which [requireTopicsFit] checks when a stream is opened.
 */
internal val BYBIT_STREAM_GROUPS = BYBIT_VENUE_PRODUCTS.map { StreamGroup(it.name) }

/**
 * The depth of a book that is read. It is Bybit's limit for spot, and is used for every product.
 */
internal const val BYBIT_BOOK_READ_DEPTH = 200

/** The depth of a book that is streamed: that of Bybit's `orderbook.50` topic. */
internal const val BYBIT_BOOK_STREAM_DEPTH = 50

/** The candle intervals that both Bybit and the model have, for reads and for streams. */
internal val BYBIT_CANDLE_INTERVALS = CandleInterval.entries.toList()

/**
 * The markets that the venue lists, from Bybit's instruments info: spot, the linear and inverse
 * perpetuals, and the linear and inverse dated futures. A market is listed whatever its status.
 * That includes markets that are trading, not yet open, in their pre-market or being delivered, and
 * closed markets that Bybit still describes.
 */
internal class BybitVenueMarkets(private val client: BybitV5MarketDataApi) {

  /**
   * Every market of Bybit that the model has an instrument for. Bybit lists markets by status, so
   * each status is asked for in turn. If a market appears twice, the first entry is used. Options
   * are left out, and so is an entry without a price or size increment, or a dated one without a
   * delivery date.
   *
   * The products are read in parallel, and the statuses of each product one after another. The HTTP
   * client sends at most five requests at a time to an exchange and queues the rest. Nine parallel
   * requests would therefore delay an order sent on the same client.
   */
  suspend fun load(): List<VenueMarket> =
      BYBIT_VENUE_PRODUCTS.allAtOnce { product ->
            // Spot has one listing, of the trading markets. It is the same for every status asked
            // for.
            val statuses = if (product == BybitProductType.spot) listOf(null) else LISTED_STATUSES
            statuses
                .flatMap { client.getInstruments(product, it) }
                .distinctBy { it.symbol }
                .mapNotNull { it.toVenueMarket(product) }
          }
          .flatten()
          .distinctBy { it.instrument }

  private companion object {
    /** With no status, Bybit lists the markets that are trading and those that are not yet open. */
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
 * The market's trading status, from Bybit's status text. A dated contract that is being delivered
 * is settling, and a market that Bybit has closed is delisted. Any other status, including the
 * pre-market one, is passed on as Bybit wrote it and does not count as trading.
 */
internal fun bybitVenueStatus(word: String?): VenueMarketStatus =
    when (word) {
      BybitV5InstrumentStatus.Trading -> VenueMarketStatus.Trading
      BybitV5InstrumentStatus.Delivering -> VenueMarketStatus.Settling
      BybitV5InstrumentStatus.Closed -> VenueMarketStatus.Delisted
      else -> VenueMarketStatus.Other(word?.takeIf { it.isNotBlank() } ?: "not given")
    }

/** The instrument of an entry of [product], or null if the model has no instrument for it. */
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
 * The venue's market for an entry of [product]. Null if the model has no instrument for it, or if
 * the entry lacks a price increment, a size increment or a contract's settlement coin. The
 * increments and contract details are the same as those of the host's market for that instrument.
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
 * Whether Bybit serves the market's data now. It does for a market that is trading or in its
 * pre-market, and does not for one it has closed. For any other status this is not known, and the
 * market is treated as not served.
 */
private fun BybitInstrument.isServed(): Boolean =
    status == BybitV5InstrumentStatus.Trading || status == BybitV5InstrumentStatus.PreLaunch

/**
 * The current funding terms of a perpetual. Bybit gives the interval in minutes, and an upper and a
 * lower limit of the rate. It gives zero for a value that it does not have.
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

/** Bybit has a book of one level, with the size on each side. It can be read and streamed. */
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

/** Candles of trades can be listed and streamed, at every interval. */
private val TRADED_CANDLES =
    CandleSeriesSpec(
        listByInstrument = NEWEST_FIRST,
        listByInstrumentBefore = NEWEST_FIRST,
        supportedListIntervals = BYBIT_CANDLE_INTERVALS,
        subscribeSource = NATIVE,
        supportedSubscribeIntervals = BYBIT_CANDLE_INTERVALS,
    )

/** Candles of the mark and index price can be listed. Bybit has no topic that streams them. */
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
 * The market data that a market of [type] has. All of it comes from Bybit and nothing is emulated.
 * - A spot market has a book, a best bid and ask, trades, the traded price, statistics and candles
 *   of its trades. Bybit reports no mark price, index price, funding or open interest for spot.
 * - A perpetual has all of those. It also has mark and index prices with candles of each,
 *   indicative funding, open interest and past funding rates.
 * - A dated future has the same as a perpetual, except funding and candles of the index price.
 *
 * If Bybit does not serve the market now ([served] is false), only the past funding rates of a
 * perpetual are available.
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
