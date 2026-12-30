package io.plurex.sdk.provider.binance.host.markets

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.LimitOrderOptionSupport
import io.plurex.sdk.execution.LimitOrderSpec
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.MarketLeverageSpec
import io.plurex.sdk.execution.MarketOrderOptionSupport
import io.plurex.sdk.execution.MarketOrderSizingSupport
import io.plurex.sdk.execution.MarketOrderSizingType
import io.plurex.sdk.execution.MarketOrderSpec
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketPositionModeSpec
import io.plurex.sdk.execution.MarketSettingEffectScope
import io.plurex.sdk.execution.MarketSettingSpecs
import io.plurex.sdk.execution.MarketStatus
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.NotionalConstraints
import io.plurex.sdk.execution.OrderTypes
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.PriceConstraints
import io.plurex.sdk.execution.SizeConstraints
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerLimitOrderSpec
import io.plurex.sdk.execution.TriggerMarketOrderSpec
import io.plurex.sdk.execution.TriggerOrderSupport
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.TriggerReferencePricePolicy
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import io.plurex.sdk.execution.ValueConstraints
import io.plurex.sdk.execution.allAtOnce
import io.plurex.sdk.provider.binance.BINANCE_ID
import io.plurex.sdk.provider.binance.client.BinanceContractType
import io.plurex.sdk.provider.binance.client.BinanceFilterType
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinanceOrderType
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import io.plurex.sdk.provider.binance.client.BinanceSymbolStatus
import io.plurex.sdk.provider.binance.client.BinanceTimeInForce
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.contractDetails
import io.plurex.sdk.provider.binance.isNameable
import io.plurex.sdk.provider.binance.toInstrument
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The markets Binance's host takes orders on, from the exchange information of the [products] it is
 * made for: spot, and the perpetuals of USDⓈ-M and of COIN-M. Each trades on Binance's own venue.
 * Dated futures are the venue's alone.
 *
 * They are loaded by [refresh], and refreshed from then on until [close], as [MarketCatalogue]
 * says.
 *
 * It is also where a symbol of Binance's is read back, for what Binance lists by symbol: the open
 * orders of an account, its positions, and the orders its streams push. That needs a symbol's name
 * alone, a [NamedSymbol], and not its rules, so it goes by every symbol Binance has ever answered
 * with, whether or not the host takes orders on it.
 */
class BinanceMarkets(
    private val client: BinanceMarketDataApi,
    val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : AutoCloseable {
  @Volatile private var names = Names()

  /** Each API is asked by one call at a time, and holds up no other API's. */
  private val asking = BinanceProduct.entries.associateWith { Mutex() }
  private val asked = ConcurrentHashMap<Pair<BinanceProduct, String>, Asked>()

  private val catalogue = MarketCatalogue(load = ::load)

  suspend fun refresh(maxAge: Duration) = catalogue.refresh(maxAge)

  override fun close() = catalogue.close()

  fun list(query: MarketsQuery, cursor: String?): Page<Market> = catalogue.list(query, cursor)

  fun get(instrument: Instrument): Market = catalogue.get(instrument)

  /**
   * What a symbol of [product] is, for an order or a position in it, or null for one the host
   * leaves out: a dated future, or a symbol of an asset the contract cannot name.
   *
   * Binance is asked about a symbol it has not answered with yet, as one it has just listed is, at
   * most once a minute. One it does not list either, or lists as a kind of contract not known here,
   * is a failure and names the symbol: an order or a position is there, and to leave it out would
   * say that it is not.
   */
  suspend fun named(product: BinanceProduct, symbol: String): NamedSymbol? {
    if (!names.has(product, symbol)) ask(product, symbol)
    if (!names.has(product, symbol))
        throw binanceError(
            ErrorCodes.UPSTREAM_FAILURE,
            "The account has an order or a position in $symbol (${product.name}), and Binance does not " +
                "list it as a market this host knows")
    return names.of(product, symbol)
  }

  /** As [named] where Binance has answered with the symbol, and null where not. It asks nothing. */
  fun ifKnown(product: BinanceProduct, symbol: String): NamedSymbol? = names.of(product, symbol)

  /** The symbol of [instrument], which need not be one the host takes orders on now. */
  fun named(instrument: Instrument): NamedSymbol =
      names.of(instrument) ?: NamedSymbol(catalogue.get(instrument))

  /**
   * Every market of the host's products that an instrument names and that has rules to trade by.
   */
  suspend fun load(): List<Market> =
      BinanceProduct.entries
          .filter { it in products }
          .allAtOnce { product ->
            val symbols = client.getExchangeInfo(product).symbols
            keep(product, symbols)
            symbols.mapNotNull { it.toMarket(product) }
          }
          .flatten()

  /** When Binance was asked about a symbol, and what the asking failed with where it did. */
  private class Asked(val at: TimeMark, val failure: ExecutionHostException?)

  /**
   * Spot answers about one symbol. A futures API answers only with all it has. The calls that wait
   * while one asks take what it is told: the names, or the failure, which stands for a few seconds
   * so that Binance is not asked again by each of them in turn.
   */
  private suspend fun ask(product: BinanceProduct, symbol: String) {
    asking.getValue(product).withLock {
      if (names.has(product, symbol)) return
      asked[product to symbol]?.let { last ->
        val since = last.at.elapsedNow()
        if (last.failure != null && since < FAILURE_STANDS) throw last.failure
        if (last.failure == null && since < ASKED_AGAIN_AFTER) return
      }
      val failure =
          try {
            keep(
                product,
                if (product == BinanceProduct.spot) listOfNotNull(client.getSpotSymbol(symbol))
                else client.getExchangeInfo(product).symbols)
            null
          } catch (e: ExecutionHostException) {
            e
          }
      asked[product to symbol] = Asked(timeSource.markNow(), failure)
      failure?.let { throw it }
    }
  }

  /**
   * A symbol that cannot be told, for a kind of contract not known here, keeps the name it had, and
   * is not known where it had none.
   */
  private fun keep(product: BinanceProduct, symbols: List<BinanceSymbol>) {
    val told =
        symbols
            .filter { it.named(product) != null || it.isLeftOut(product) }
            .associate { (product to it.symbol) to it.named(product) }
    synchronized(this) { names += told }
  }

  /** Null for a symbol that Binance lists and the host leaves out. */
  private class Names(
      private val bySymbol: Map<Pair<BinanceProduct, String>, NamedSymbol?> = emptyMap()
  ) {
    private val byInstrument = bySymbol.values.filterNotNull().associateBy { it.instrument }

    fun has(product: BinanceProduct, symbol: String) = (product to symbol) in bySymbol

    fun of(product: BinanceProduct, symbol: String) = bySymbol[product to symbol]

    fun of(instrument: Instrument) = byInstrument[instrument]

    operator fun plus(more: Map<Pair<BinanceProduct, String>, NamedSymbol?>) =
        Names(bySymbol + more)
  }

  private companion object {
    val ASKED_AGAIN_AFTER = 1.minutes
    val FAILURE_STANDS = 5.seconds
  }
}

/**
 * A symbol of Binance's as the host names it, which is enough to find, read and cancel what is in
 * it. The rules a new order is held to are its [Market]'s.
 */
class NamedSymbol(
    val symbol: String,
    val instrument: Instrument,
    /** What a contract settles in. Spot settles in nothing. */
    val settlementAsset: String?,
) {
  constructor(
      market: Market
  ) : this(market.symbol, market.instrument, market.contractDetails.settlementAsset)
}

private fun BinanceSymbol.named(product: BinanceProduct): NamedSymbol? =
    toInstrument(product)
        ?.takeIf { it.type in HOSTED }
        ?.let { NamedSymbol(symbol, it, marginAsset?.takeIf { asset -> asset.isNotBlank() }) }

/** Whether the host leaves the symbol out: a dated future, or one the contract cannot name. */
private fun BinanceSymbol.isLeftOut(product: BinanceProduct): Boolean =
    !isNameable || (product != BinanceProduct.spot && contractType in BinanceContractType.DATED)

/**
 * Whether the host takes orders on a market, from Binance's word for the symbol. It does on one
 * that is trading, and on none in a state Binance documents as taking no new order. Any other word
 * is kept as Binance's own, and is never read as open. The venue reads the same words in
 * [io.plurex.sdk.provider.binance.venue.binanceVenueStatus].
 */
internal fun binanceHostStatus(word: String?): MarketStatus =
    when (word) {
      BinanceSymbolStatus.TRADING -> MarketStatus.Open
      BinanceSymbolStatus.END_OF_DAY,
      BinanceSymbolStatus.HALT,
      BinanceSymbolStatus.BREAK,
      BinanceSymbolStatus.PRE_DELIVERING,
      BinanceSymbolStatus.DELIVERING,
      BinanceSymbolStatus.DELIVERED,
      BinanceSymbolStatus.PRE_SETTLE,
      BinanceSymbolStatus.SETTLING,
      BinanceSymbolStatus.CLOSE -> MarketStatus.Closed
      else -> MarketStatus.Other(word?.takeIf { it.isNotBlank() } ?: "not given")
    }

private val GTC_IOC_FOK = listOf(LimitOrderTif.GTC, LimitOrderTif.IOC, LimitOrderTif.FOK)
private val EITHER_WAY = listOf(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)

/**
 * A leverage is a whole number, from 1 to the symbol's own maximum. Binance tells that maximum to
 * an account alone, so this is the highest it has, on `BTCUSDT` for one, until
 * [io.plurex.sdk.provider.binance.host.settings.BinanceLeverageMaximums] knows the symbol's.
 */
private val LEVERAGE =
    MarketLeverageSpec(
        min = BigDecimal.ONE,
        max = BigDecimal(150),
        step = BigDecimal.ONE,
        supportsGet = true,
        setEffectScope = MarketSettingEffectScope.MARKET,
    )

/** One setting for USDⓈ-M and COIN-M together: every symbol of both is hedged, or none is. */
private val POSITION_MODE =
    MarketPositionModeSpec(
        supportedModes = listOf(PositionMode.NETTING, PositionMode.HEDGING),
        supportsGet = true,
        setEffectScope = MarketSettingEffectScope.ACCOUNT,
    )

/**
 * The host's market of a symbol of [product], with its order rules from the symbol's filters, or
 * null for a symbol the host has no market of: a dated future, a spot pair not traded on spot, or
 * one with no price or quantity step.
 * - A limit order is good till cancelled, immediate or cancel, or fill or kill. Post only is spot's
 *   `LIMIT_MAKER` order type and a futures API's `GTX` time in force, where the symbol lists it.
 * - A market order is sized in the base asset, and on spot in the quote asset too where the symbol
 *   says so. Binance fills what it can at once and cancels the rest.
 * - An order can wait on a trigger: a stop and a take profit, which between them trigger either way
 *   for either side. Spot measures the trigger against the last traded price. On a futures API the
 *   order says whether that or the mark price is the one, and Binance's algo service holds the
 *   order until then. A trigger limit order there can be post only, as a limit order can.
 * - A futures order can be reduce only, and can open or close one side of a hedged position.
 */
internal fun BinanceSymbol.toMarket(product: BinanceProduct): Market? {
  val instrument = toInstrument(product) ?: return null
  val spot = product == BinanceProduct.spot
  if (instrument.type !in HOSTED || (spot && isSpotTradingAllowed == false)) return null
  val details = contractDetails(product) ?: return null
  val tick = filter(BinanceFilterType.PRICE_FILTER)?.tickSize?.positive() ?: return null
  val lot = filter(BinanceFilterType.LOT_SIZE)
  val step = lot?.stepSize?.positive() ?: return null

  val notional = filter(BinanceFilterType.NOTIONAL)
  val minNotional = filter(BinanceFilterType.MIN_NOTIONAL)
  val leastValue = (notional?.minNotional ?: minNotional?.minNotional ?: minNotional?.notional)
  val leastOnMarket = notional?.applyMinToMarket ?: minNotional?.applyToMarket ?: false

  val price = PriceConstraints(tick)
  val size = SizeConstraints(step, min = lot.minQty?.positive())
  val value = ValueConstraints(leastValue?.positive())
  val timeInForce = if (spot) GTC_IOC_FOK else GTC_IOC_FOK.filter { it.name in this.timeInForce }
  val limitOptions =
      LimitOrderOptionSupport(
          supportsReduceOnly = !spot,
          supportedTimeInForce = timeInForce,
          supportsPostOnly =
              if (spot) BinanceOrderType.LIMIT_MAKER in orderTypes
              else BinanceTimeInForce.GTX in this.timeInForce,
          supportsPositionEffect = !spot,
      )
  val marketOptions =
      MarketOrderOptionSupport(
          supportsReduceOnly = !spot,
          supportedTimeInForce = listOf(MarketOrderTif.IOC),
          supportsPositionEffect = !spot,
      )
  // A market order has a lot of its own, which states no step where it is the limit order's.
  val marketLot = filter(BinanceFilterType.MARKET_LOT_SIZE)
  val marketSize =
      SizeConstraints(
          marketLot?.stepSize?.positive() ?: step,
          min = listOfNotNull(lot.minQty, marketLot?.minQty).maxOrNull()?.positive(),
      )
  val bySize = listOf(MarketOrderSizingType.SIZE)
  val byQuote = spot && quoteOrderQtyMarketAllowed == true
  val sizing = if (byQuote) bySize + MarketOrderSizingType.NOTIONAL else bySize
  val trigger =
      TriggerOrderSupport(
          price = price,
          referencePrice =
              if (spot) TriggerReferencePricePolicy.HostSelected(TriggerReferencePrice.LAST_TRADE)
              else
                  TriggerReferencePricePolicy.UserSelectable(
                      listOf(TriggerReferencePrice.LAST_TRADE, TriggerReferencePrice.MARK)),
          sellConditions = EITHER_WAY,
          buyConditions = EITHER_WAY,
      )
  fun takes(vararg types: String) = types.all { it in orderTypes }

  return Market(
      instrument = instrument,
      symbol = symbol,
      // Futures drop one 3 days after it was placed, and spot 90 days after it closed.
      untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily,
      contractDetails = details,
      orderTypes =
          OrderTypes(
              limit = LimitOrderSpec(price, size, value, limitOptions),
              market =
                  MarketOrderSpec(
                          sizingSupport = MarketOrderSizingSupport(buy = sizing, sell = sizing),
                          size = marketSize,
                          notional =
                              if (byQuote)
                                  NotionalConstraints(
                                      increment =
                                          quoteAssetPrecision?.let {
                                            BigDecimal.ONE.movePointLeft(it)
                                          },
                                      min = leastValue?.positive().takeIf { leastOnMarket },
                                  )
                              else null,
                          options = marketOptions,
                      )
                      .takeIf { takes(BinanceOrderType.MARKET) },
              triggerLimit =
                  TriggerLimitOrderSpec(
                          price = price,
                          size = size,
                          value = value,
                          options =
                              if (spot) limitOptions.copy(supportsPostOnly = false)
                              else limitOptions,
                          trigger = trigger,
                      )
                      .takeIf {
                        if (spot)
                            takes(
                                BinanceOrderType.STOP_LOSS_LIMIT,
                                BinanceOrderType.TAKE_PROFIT_LIMIT)
                        else takes(BinanceOrderType.STOP, BinanceOrderType.TAKE_PROFIT)
                      },
              triggerMarket =
                  TriggerMarketOrderSpec(
                          sizingSupport = MarketOrderSizingSupport(buy = bySize, sell = bySize),
                          size = marketSize,
                          notional = null,
                          options = marketOptions,
                          trigger = trigger,
                      )
                      .takeIf {
                        if (spot) takes(BinanceOrderType.STOP_LOSS, BinanceOrderType.TAKE_PROFIT)
                        else
                            takes(BinanceOrderType.STOP_MARKET, BinanceOrderType.TAKE_PROFIT_MARKET)
                      },
          ),
      settingSpecs =
          if (spot) MarketSettingSpecs()
          else MarketSettingSpecs(leverage = LEVERAGE, positionMode = POSITION_MODE),
      venueId = BINANCE_ID,
      status = binanceHostStatus(state),
  )
}

private val HOSTED = setOf(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)

private fun BigDecimal.positive(): BigDecimal? = takeIf { it.signum() > 0 }
