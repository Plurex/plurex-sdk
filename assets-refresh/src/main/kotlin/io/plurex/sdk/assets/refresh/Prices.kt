package io.plurex.sdk.assets.refresh

import java.math.BigDecimal

/** A name's price on one provider, and the market it was read from. */
internal data class ReferencePrice(val price: BigDecimal, val market: String)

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
)

/** Whether the market is trading and has a price. */
internal fun ObservedMarket.isLive(): Boolean =
    status in RefreshSettings.TRADING_STATUSES && lastPrice != null

/**
 * The reference price of each name: the last price of a live market the name is the base of, whose
 * quote is one of [RefreshSettings.PRICE_QUOTES]. A spot market is taken before a perpetual, then
 * the quotes in their order, then the first symbol.
 */
internal fun referencePrices(markets: List<ObservedMarket>): Map<String, ReferencePrice> =
    markets
        .filter {
          it.isLive() &&
              it.kind in RefreshSettings.PRICE_KINDS &&
              it.quote in RefreshSettings.PRICE_QUOTES
        }
        .groupBy { it.base }
        .mapValues { (_, priced) ->
          val best =
              priced.minWith(
                  compareBy(
                      { RefreshSettings.PRICE_KINDS.indexOf(it.kind) },
                      { RefreshSettings.PRICE_QUOTES.indexOf(it.quote) },
                      { it.symbol },
                  ))
          ReferencePrice(BigDecimal(best.lastPrice), "${best.product}/${best.symbol}")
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
