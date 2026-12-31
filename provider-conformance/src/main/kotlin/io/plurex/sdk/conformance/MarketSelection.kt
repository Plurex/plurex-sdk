package io.plurex.sdk.conformance

import io.plurex.sdk.execution.*
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlinx.coroutines.delay

/** The markets a run checks in, the leverage it trades them at, and what picking them found. */
internal data class MarketSelection(
    val markets: List<Market>,
    /** The leverage to trade a market at, where the account's own does not fund the least order. */
    val tradingLeverage: Map<Instrument, BigDecimal>,
    val notes: List<String>,
)

/** Whether the account can fund the least order in a derivative market, and at what leverage. */
internal sealed interface Funding {
  /** The account's leverage funds it, or there is nothing to go by. */
  data object AsItIs : Funding

  data class AtLeverage(val leverage: BigDecimal) : Funding

  data class Unfunded(val reason: String) : Funding
}

/**
 * Picks the markets a run checks in: for each kind of instrument, one the host takes orders on now
 * that the account's balances can trade in, preferring the most traded assets, and for a derivative
 * one whose least order the account's collateral funds, at a higher leverage where the market lets
 * it be set.
 */
internal object MarketSelector {
  private val PREFERRED_BASES = setOf("BTC", "ETH", "SOL", "BNB", "XRP", "DOGE")
  private val PREFERRED_QUOTES = setOf("USDT", "USDC", "USD", "ZAR")

  /** Taken for one unit when collateral in one is measured against an order's value in another. */
  private val USD_ASSETS = setOf("USD", "USDT", "USDC")
  private val LEAST_QUOTE = BigDecimal("5")
  private val LEAST_BASE = BigDecimal("0.001")

  /** How many derivative markets of one kind are tried for one that can be funded. */
  private const val MOST_CANDIDATES = 6

  suspend fun select(
      host: ExecutionHost,
      credential: Credential,
      topOfBook: TopOfBookSource,
      config: ConformanceConfig,
  ): MarketSelection {
    val leverage = linkedMapOf<Instrument, BigDecimal>()
    val notes = mutableListOf<String>()
    if (config.markets.isNotEmpty()) {
      for (market in config.markets.filter { it.instrument.isDerivative() }) {
        when (val funding = funding(host, credential, topOfBook, market)) {
          Funding.AsItIs -> Unit
          is Funding.AtLeverage -> leverage[market.instrument] = funding.leverage
          is Funding.Unfunded -> notes += "${market.instrument}: ${funding.reason}"
        }
      }
      return MarketSelection(config.markets, leverage, notes)
    }

    val all = host.listEvery { host.listMarkets(cursor = it) }
    val balances =
        host
            .listEvery { host.listWallets(credential, it) }
            .groupBy { it.asset }
            .mapValues { (_, wallets) ->
              wallets.fold(BigDecimal.ZERO) { sum, w -> sum + w.available }
            }
    val funded = balances.values.any { it.signum() > 0 }
    val selected = mutableListOf<Market>()
    for (type in InstrumentType.entries.filter { it in config.instrumentTypes }) {
      val listed = all.filter { it.instrument.type == type }
      if (listed.isEmpty()) continue
      // Orders are placed only where the host says it takes them.
      var candidates = listed.filter { it.status == MarketStatus.Open }
      if (candidates.isEmpty()) {
        notes += "$type: no market is checked, because the host accepts orders in none of them now"
        continue
      }
      if (!funded) {
        notes += "$type: no market is checked, because the account has no balance available"
        continue
      }
      if (type == InstrumentType.SPOT) {
        val market = pick(type, candidates, balances)
        if (market != null) selected += market
        else notes += "$type: no market is checked, because none matches the account's balances"
        continue
      }
      var reason = "none matches the account's balances"
      for (attempt in 0 until MOST_CANDIDATES) {
        val candidate = pick(type, candidates, balances) ?: break
        candidates = candidates.filter { it.instrument != candidate.instrument }
        if (attempt > 0) delay(config.pause)
        when (val funding = funding(host, credential, topOfBook, candidate)) {
          Funding.AsItIs -> selected += candidate
          is Funding.AtLeverage -> {
            selected += candidate
            leverage[candidate.instrument] = funding.leverage
          }
          is Funding.Unfunded -> {
            reason = "${candidate.instrument}: ${funding.reason}"
            continue
          }
        }
        break
      }
      if (selected.none { it.instrument.type == type })
          notes += "$type: no market is checked, because $reason"
    }
    return MarketSelection(selected, leverage, notes)
  }

  /** The best of [candidates] the account's [balances] can trade in, or null when there is none. */
  fun pick(
      type: InstrumentType,
      candidates: List<Market>,
      balances: Map<String, BigDecimal>
  ): Market? {
    fun balance(asset: String?) = balances[asset] ?: BigDecimal.ZERO
    fun Market.preferredBase() = instrument.base in PREFERRED_BASES
    fun Market.preferredQuote() = instrument.quote in PREFERRED_QUOTES
    fun Market.tradable(): Boolean {
      val base = balance(instrument.base)
      val quote = balance(instrument.quote)
      val settlement = balance(contractDetails.settlementAsset)
      return when (type) {
        InstrumentType.SPOT ->
            (quote >= LEAST_QUOTE && preferredQuote() && preferredBase()) ||
                (base >= LEAST_BASE && preferredBase())
        // Some of the asset is enough: whether the least order is funded is asked of the account's
        // collateral, which may be in other assets.
        InstrumentType.PERP -> settlement.signum() > 0 || quote.signum() > 0
        InstrumentType.PERP_INV -> settlement.signum() > 0 || base.signum() > 0
        else -> settlement.signum() > 0 || quote.signum() > 0
      }
    }
    return candidates
        .filter { it.tradable() }
        .maxByOrNull { market ->
          var score = 0
          if (market.preferredBase() && market.preferredQuote()) score += 100_000
          if (market.preferredBase()) score += 10_000
          if (market.instrument.base == "BTC") score += 5_000
          if (market.instrument.base == "ETH") score += 3_000
          if (market.preferredQuote()) score += 1_000
          if (market.instrument.quote == "USDT") score += 500
          if (market.instrument.quote == "USDC") score += 300
          if (market.orderTypes.market != null) score += 100
          score
        }
  }

  /**
   * Whether the account's collateral funds the least order in [market], a derivative, with a fifth
   * to spare: at the leverage it has, at a higher one the market accepts, or not at all.
   */
  suspend fun funding(
      host: ExecutionHost,
      credential: Credential,
      topOfBook: TopOfBookSource,
      market: Market,
  ): Funding =
      try {
        fundingOf(host, credential, topOfBook, market)
      } catch (e: ExecutionHostException) {
        // A state that cannot be read is for the check of that state to report, not for the run.
        Funding.Unfunded("the account's state in it cannot be read: ${e.error.code}")
      }

  private suspend fun fundingOf(
      host: ExecutionHost,
      credential: Credential,
      topOfBook: TopOfBookSource,
      market: Market,
  ): Funding {
    val instrument = market.instrument
    val state =
        host.getMarketState(credential, instrument) as? MarketState.Derivative
            ?: return Funding.AsItIs
    val leverage =
        when (val setting = state.leverageSetting) {
          is MarketLeverageSetting.Enabled -> setting.leverage
          null -> BigDecimal.ONE
          else -> return Funding.Unfunded("its leverage is reported as $setting")
        }
    val book = topOfBook.topOfBook(instrument)
    val price = book.ask ?: book.bid ?: return Funding.AsItIs
    val value =
        market.contractDetails.quoteValue(instrument, price, market.smallestLimitSize(price))
            ?: return Funding.AsItIs
    val collateral = state.collateral
    val needed =
        when {
          collateral.valueAsset == instrument.quote -> value
          collateral.valueAsset == instrument.base -> value.divide(price, MathContext.DECIMAL128)
          collateral.valueAsset in USD_ASSETS && instrument.quote in USD_ASSETS -> value
          else ->
              return Funding.Unfunded(
                  "its collateral is valued in ${collateral.valueAsset}, but its " +
                      "orders are not valued in that asset")
        }
    val required =
        if (collateral.available.signum() > 0)
            needed.multiply(BigDecimal("1.2")).divide(collateral.available, MathContext.DECIMAL128)
        else null
    if (required != null && required <= leverage) return Funding.AsItIs
    val target =
        if (host.host.setsLeverage(market))
            minimumSupportedLeverage(market.settingSpecs.leverage, required)
        else null
    return when {
      target == null ->
          Funding.Unfunded(
              "its minimum order cannot be funded with ${collateral.available} " +
                  "${collateral.valueAsset}, at the account's leverage or at any other the " +
                  "run can set")
      target.compareTo(leverage) == 0 -> Funding.AsItIs
      else -> Funding.AtLeverage(target)
    }
  }

  /**
   * The least leverage [spec] accepts that is at least [required], or null when it accepts none.
   */
  fun minimumSupportedLeverage(spec: MarketLeverageSpec?, required: BigDecimal?): BigDecimal? {
    if (spec == null || required == null || required.signum() <= 0) return null
    if (spec.step.signum() <= 0) return spec.min.takeIf { it >= required }
    val steps =
        (required - spec.min).max(BigDecimal.ZERO).divide(spec.step, 0, RoundingMode.CEILING)
    return (spec.min + steps * spec.step).takeIf { it <= spec.max }
  }
}
