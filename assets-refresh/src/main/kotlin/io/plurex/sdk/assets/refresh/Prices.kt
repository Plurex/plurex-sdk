package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.MarketKind as KindOfMarket
import java.math.BigDecimal

/**
 * A name's price on one provider, and the market it was read from. [dayChange] is how far that
 * market's price moved over the last 24 hours, as a fraction. It is null when the exchange does not
 * say.
 */
internal data class ReferencePrice(
    val price: BigDecimal,
    val market: String,
    val dayChange: BigDecimal? = null,
)

/**
 * Whether two prices moved by a similar amount over the last 24 hours, within
 * [RefreshSettings.DAY_CHANGE_TOLERANCE]. If either exchange gives no change, there is nothing to
 * compare and the answer is true.
 */
internal fun movedAlike(a: ReferencePrice, b: ReferencePrice): Boolean =
    a.dayChange == null ||
        b.dayChange == null ||
        (a.dayChange - b.dayChange).abs() <= RefreshSettings.DAY_CHANGE_TOLERANCE

/** What one provider's observation says about its names. */
internal class ObservedNames(
    val provider: String,
    val observedAt: String,
    /** Every name the provider uses, in any market. */
    val all: Set<String>,
    /** The names in at least one market that is trading and has a price. */
    val considered: Set<String>,
    /** The considered names that are the quote of at least one such market. */
    val quotes: Set<String>,
    /** The reference price of each name that has one. */
    val prices: Map<String, ReferencePrice>,
    /**
     * The price of each name in each kind of market where it has one. The inner key is a
     * [MarketKind].
     */
    val pricesByKind: Map<String, Map<String, ReferencePrice>>,
    /**
     * For each considered name, the exchange's words for what the name is, taken from the live
     * markets where the name is the base. A name is missing when the exchange has no word for it.
     */
    val underlyings: Map<String, Set<String>>,
    /**
     * For each considered name, the kinds of live market where the exchange uses it as the base,
     * the quote or the settlement asset. Kinds that the catalogue has no word for are not included.
     */
    val kinds: Map<String, Set<KindOfMarket>>,
)

/**
 * Converts a kind of market in an observation to the catalogue's kind, where the catalogue has one.
 */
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
 * The price of each name in each kind of market where it has one. It is the last price of a live
 * market of that kind with the name as its base and one of [RefreshSettings.PRICE_QUOTES] as its
 * quote. If there are several, the earliest quote in that list is used, and then the first symbol.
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
 * The reference price of each name. It is the spot price if the name has one, and otherwise the
 * perpetual price.
 */
internal fun referencePrices(markets: List<ObservedMarket>): Map<String, ReferencePrice> =
    pricesByKind(markets).mapValues { (_, byKind) ->
      RefreshSettings.PRICE_KINDS.firstNotNullOf { byKind[it] }
    }

/**
 * The two prices to use when comparing two names. Both come from the first kind of market where
 * both names have a price, so that a spot price is compared with a spot price. If they have no kind
 * in common, each name's reference price is used. Null when either name has no price.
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

/** Collects what [observation] says about its provider's names. */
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

/**
 * Whether the larger price is above the smaller by no more than [tolerance], which is a fraction.
 */
internal fun within(a: BigDecimal, b: BigDecimal, tolerance: BigDecimal): Boolean =
    a.max(b) <= a.min(b) * (BigDecimal.ONE + tolerance)

/** Whether two prices are close enough to pass the price check. */
internal fun agree(a: BigDecimal, b: BigDecimal): Boolean =
    within(a, b, RefreshSettings.PRICE_TOLERANCE)

/** Whether a price is close enough to 1 to be that of a stablecoin. */
internal fun isNearOne(price: BigDecimal): Boolean =
    (price - BigDecimal.ONE).abs() <= RefreshSettings.STABLECOIN_BAND
