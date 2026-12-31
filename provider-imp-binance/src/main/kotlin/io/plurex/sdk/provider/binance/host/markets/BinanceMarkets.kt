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
 * The markets of the Binance host, from the exchange information of its [products]: spot, USDⓈ-M
 * perpetuals and COIN-M perpetuals. Orders in all of them trade on the Binance venue. Dated futures
 * are available on the venue but not on the host.
 *
 * The first [refresh] loads the markets. They are then refreshed in the background until [close],
 * as [MarketCatalogue] describes.
 *
 * This class also converts Binance's symbols back to instruments. The host needs this for an
 * account's open orders, its positions and the orders that its streams push. Only the symbol's name
 * is needed for that, as a [NamedSymbol], and not its trading rules. It therefore works for every
 * symbol that Binance has ever returned, even if the host does not accept orders on it.
 */
class BinanceMarkets(
    private val client: BinanceMarketDataApi,
    val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : AutoCloseable {
  @Volatile private var names = Names()

  /**
   * Allows only one lookup at a time for each API. A lookup on one API does not block the others.
   */
  private val asking = BinanceProduct.entries.associateWith { Mutex() }
  private val asked = ConcurrentHashMap<Pair<BinanceProduct, String>, Asked>()

  private val catalogue = MarketCatalogue(load = ::load)

  suspend fun refresh(maxAge: Duration) = catalogue.refresh(maxAge)

  override fun close() = catalogue.close()

  fun list(query: MarketsQuery, cursor: String?): Page<Market> = catalogue.list(query, cursor)

  fun get(instrument: Instrument): Market = catalogue.get(instrument)

  /**
   * The name and instrument of a symbol of [product], for an order or a position in it. It is null
   * if the host leaves the symbol out, because it is a dated future or because an instrument cannot
   * hold the name of its asset.
   *
   * If the symbol is not known, for example because it has just been listed, Binance is asked about
   * it at most once a minute. The call fails if Binance does not list the symbol either, or lists
   * it as an unknown kind of contract. The error names the symbol. Leaving the symbol out silently
   * would hide an order or a position that does exist.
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

  /** Like [named], but returns null for an unknown symbol and never calls Binance. */
  fun ifKnown(product: BinanceProduct, symbol: String): NamedSymbol? = names.of(product, symbol)

  /** The symbol of [instrument]. The host does not have to be accepting orders on it now. */
  fun named(instrument: Instrument): NamedSymbol =
      names.of(instrument) ?: NamedSymbol(catalogue.get(instrument))

  /**
   * Loads every market of the host's products that an instrument can name and that has trading
   * rules.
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

  /** When Binance was last asked about a symbol, and the error if that request failed. */
  private class Asked(val at: TimeMark, val failure: ExecutionHostException?)

  /**
   * Asks Binance about [symbol]. Spot can return a single symbol, but a futures API always returns
   * all of them.
   *
   * Calls that wait for a request in progress use its result. A failure is reused for a few
   * seconds, so that the waiting calls do not each repeat the request.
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
   * Stores the names of [symbols]. A symbol with an unknown kind of contract is skipped: it keeps
   * the name it already had, or stays unknown if it had none.
   */
  private fun keep(product: BinanceProduct, symbols: List<BinanceSymbol>) {
    val told =
        symbols
            .filter { it.named(product) != null || it.isLeftOut(product) }
            .associate { (product to it.symbol) to it.named(product) }
    synchronized(this) { names += told }
  }

  /** A symbol maps to null if Binance lists it but the host leaves it out. */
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
 * A Binance symbol and its instrument. This is enough to find, read and cancel orders in it. The
 * rules for new orders are in its [Market].
 */
class NamedSymbol(
    val symbol: String,
    val instrument: Instrument,
    /** The asset that a contract settles in. It is null for spot. */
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

/**
 * Whether the host leaves the symbol out, because it is a dated future or because an instrument
 * cannot name it.
 */
private fun BinanceSymbol.isLeftOut(product: BinanceProduct): Boolean =
    !isNameable || (product != BinanceProduct.spot && contractType in BinanceContractType.DATED)

/**
 * Converts Binance's status for a symbol to the host's market status. The market is open only if
 * the symbol is trading. It is closed in every state in which Binance documents that it accepts no
 * new orders. Any other status is kept as Binance's own word, and is never treated as open. The
 * venue converts the same statuses in [io.plurex.sdk.provider.binance.venue.binanceVenueStatus].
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
 * Leverage is a whole number, from 1 to the symbol's maximum. Binance sends that maximum only to a
 * signed request. Until [io.plurex.sdk.provider.binance.host.settings.BinanceLeverageMaximums] has
 * read it, this is the highest maximum of any symbol, such as that of `BTCUSDT`.
 */
private val LEVERAGE =
    MarketLeverageSpec(
        min = BigDecimal.ONE,
        max = BigDecimal(150),
        step = BigDecimal.ONE,
        supportsGet = true,
        setEffectScope = MarketSettingEffectScope.MARKET,
    )

/** USDⓈ-M and COIN-M share one setting, so either every symbol of both is hedged or none is. */
private val POSITION_MODE =
    MarketPositionModeSpec(
        supportedModes = listOf(PositionMode.NETTING, PositionMode.HEDGING),
        supportsGet = true,
        setEffectScope = MarketSettingEffectScope.ACCOUNT,
    )

/**
 * The host's market for a symbol of [product], with its order rules taken from the symbol's
 * filters. It is null if the host has no market for the symbol. That is so for a dated future, for
 * a spot symbol without spot trading, and for a symbol with no price or quantity step.
 * - A limit order can be good till cancelled, immediate or cancel, or fill or kill. Post only is
 *   the `LIMIT_MAKER` order type on spot and the `GTX` time in force on futures. It is supported
 *   only if the symbol lists it.
 * - A market order is sized in the base asset. On spot it can also be sized in the quote asset if
 *   the symbol allows it. Binance fills what it can at once and cancels the rest.
 * - Trigger orders use Binance's stop and take profit types. Together these allow a trigger in
 *   either direction for both buys and sells. Spot compares the trigger with the last traded price.
 *   On futures, the order chooses between the last traded price and the mark price, and Binance's
 *   algo service holds the order until it triggers. A futures trigger limit order can be post only.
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
  // Market orders have their own lot size filter. If that has no step, the step for limit orders
  // applies.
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
      // A closed order that never traded is dropped 3 days after it was placed on futures, and 90
      // days after it closed on spot.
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
