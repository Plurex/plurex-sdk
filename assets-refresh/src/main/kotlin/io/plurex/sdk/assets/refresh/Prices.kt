package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.MarketKind as KindOfMarket
import java.math.BigDecimal

/**
 * A name's price on one provider, the market it was read from, and how far that market's price
 * moved over the last 24 hours, as a fraction, where the exchange says.
 */
internal data class ReferencePrice(
    val price: BigDecimal,
    val market: String,
    val dayChange: BigDecimal? = null,
)

/**
 * Whether two prices moved alike over the last 24 hours, by [RefreshSettings.DAY_CHANGE_TOLERANCE].
 * Where either exchange gives no change there is nothing to tell them apart by, and they do.
 */
internal fun movedAlike(a: ReferencePrice, b: ReferencePrice): Boolean =
    a.dayChange == null ||
        b.dayChange == null ||
        (a.dayChange - b.dayChange).abs() <= RefreshSettings.DAY_CHANGE_TOLERANCE

/** What one provider's observation says of its names. */
internal class ObservedNames(
    val provider: String,
    val observedAt: String,
    /** Every name the provider uses, in any market. */
    val all: Set<String>,
    /** The names in at least one market that is trading and has a price. */
    val considered: Set<String>,
    /** The considered names that such a market is quoted in. */
    val quotes: Set<String>,
    /** The reference price of each name that has one. */
    val prices: Map<String, ReferencePrice>,
    /** The price of each name in each kind of market it has one in, by [MarketKind]. */
    val pricesByKind: Map<String, Map<String, ReferencePrice>>,
    /**
     * For each considered name, every word the exchange has for what a trading market is of that
     * the name is the base of. A name the exchange has no word for is not here.
     */
    val underlyings: Map<String, Set<String>>,
    /**
     * For each considered name, the kinds of trading market the exchange uses it in, as a base, a
     * quote or what a market settles in. A market of a kind the catalogue has no word for is not
     * counted.
     */
    val kinds: Map<String, Set<KindOfMarket>>,
)

/** The catalogue's word for each kind of market an observation has, where it has one. */
private val KINDS: Map<String, KindOfMarket> =
    mapOf(
        MarketKind.SPOT to KindOfMarket.SPOT,
        MarketKind.PERPETUAL to KindOfMarket.PERPETUAL,
        MarketKind.FUTURE to KindOfMarket.FUTURE,
        MarketKind.OPTION to KindOfMarket.OPTION,
    )

/** Whether the market is trading and has a price. */
internal fun ObservedMarket.isLive(): Boolean =
    status in RefreshSettings.TRADING_STATUSES && lastPrice != null

/**
 * The price of each name in each kind of market it has one in: the last price of a live market of
 * that kind the name is the base of, whose quote is one of [RefreshSettings.PRICE_QUOTES]. The
 * quotes are taken in their order, and then the first symbol.
 */
internal fun pricesByKind(markets: List<ObservedMarket>): Map<String, Map<String, ReferencePrice>> =
    markets
        .filter {
          it.isLive() &&
              it.kind in RefreshSettings.PRICE_KINDS &&
              it.quote in RefreshSettings.PRICE_QUOTES
        }
        .groupBy { it.base }
        .mapValues { (_, priced) ->
          priced
              .groupBy { it.kind }
              .mapValues { (_, ofKind) ->
                val best =
                    ofKind.minWith(
                        compareBy(
                            { RefreshSettings.PRICE_QUOTES.indexOf(it.quote) }, { it.symbol }))
                ReferencePrice(
                    BigDecimal(best.lastPrice),
                    "${best.product}/${best.symbol}",
                    best.dayChange?.let(::BigDecimal),
                )
              }
        }

/**
 * The reference price of each name: its price in the first kind of market it has one in, a spot
 * market before a perpetual.
 */
internal fun referencePrices(markets: List<ObservedMarket>): Map<String, ReferencePrice> =
    pricesByKind(markets).mapValues { (_, byKind) ->
      RefreshSettings.PRICE_KINDS.firstNotNullOf { byKind[it] }
    }

/**
 * The prices two names are compared by: each one's price in the first kind of market both have a
 * price in, so that a spot price is held against a spot price. Where they share no kind it is each
 * one's reference price. Null where either has no price.
 */
internal fun comparable(
    a: Map<String, ReferencePrice>?,
    b: Map<String, ReferencePrice>?,
): Pair<ReferencePrice, ReferencePrice>? {
  if (a.isNullOrEmpty() || b.isNullOrEmpty()) return null
  val shared = RefreshSettings.PRICE_KINDS.firstOrNull { it in a && it in b }
  fun reference(prices: Map<String, ReferencePrice>) =
      RefreshSettings.PRICE_KINDS.firstNotNullOf { prices[it] }
  return if (shared != null) a.getValue(shared) to b.getValue(shared)
  else reference(a) to reference(b)
}

/** What [observation] says of its provider's names. */
internal fun observedNames(observation: Observation): ObservedNames {
  fun names(markets: List<ObservedMarket>) =
      markets.flatMap { listOfNotNull(it.base, it.quote, it.settlement) }.toSet()
  val live = observation.markets.filter { it.isLive() }
  return ObservedNames(
      provider = observation.provider,
      observedAt = observation.observedAt,
      all = names(observation.markets),
      considered = names(live),
      quotes = live.map { it.quote }.toSet(),
      prices = referencePrices(observation.markets),
      pricesByKind = pricesByKind(observation.markets),
      underlyings =
          live
              .filter { it.underlying != null }
              .groupBy({ it.base }, { it.underlying!! })
              .mapValues { (_, words) -> words.toSet() },
      kinds =
          live
              .flatMap { market ->
                val kind = KINDS[market.kind] ?: return@flatMap emptyList()
                listOfNotNull(market.base, market.quote, market.settlement).map { it to kind }
              }
              .groupBy({ it.first }, { it.second })
              .mapValues { (_, kinds) -> kinds.toSet() },
  )
}

/** Whether the larger of two prices is no more than [tolerance], a fraction, above the smaller. */
internal fun within(a: BigDecimal, b: BigDecimal, tolerance: BigDecimal): Boolean =
    a.max(b) <= a.min(b) * (BigDecimal.ONE + tolerance)

/** Whether two prices agree, as the price check has it. */
internal fun agree(a: BigDecimal, b: BigDecimal): Boolean =
    within(a, b, RefreshSettings.PRICE_TOLERANCE)

/** Whether a price is as close to 1 as a stablecoin's is. */
internal fun isNearOne(price: BigDecimal): Boolean =
    (price - BigDecimal.ONE).abs() <= RefreshSettings.STABLECOIN_BAND
