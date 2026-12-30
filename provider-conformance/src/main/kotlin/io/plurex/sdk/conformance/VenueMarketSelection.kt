package io.plurex.sdk.conformance

import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueMarket

/** The markets a venue's run checks in, every market the venue lists, and what picking found. */
internal data class VenueMarketSelection(
    val markets: List<VenueMarket>,
    val catalogue: List<VenueMarket>,
    val notes: List<String>,
)

/**
 * Picks the markets a venue's run checks in: each market the run was asked for that the venue
 * lists, and one more for each kind of instrument none of those is of. A market that is trading is
 * picked before one that is not, then one of the most traded assets, then one with more to read: a
 * stream is held to sending updates, which a busy market does.
 */
internal object VenueMarketSelector {
  private val PREFERRED_BASES = setOf("BTC", "ETH", "SOL", "BNB", "XRP", "DOGE")
  private val PREFERRED_QUOTES = setOf("USDT", "USDC", "USD", "ZAR")

  suspend fun select(venue: ExecutionVenue, config: VenueConformanceConfig): VenueMarketSelection {
    val catalogue = venue.everyMarket(config.mostPages)
    val notes = mutableListOf<String>()
    val selected = mutableListOf<VenueMarket>()
    for (instrument in config.instruments.distinct()) {
      val market = catalogue.find { it.instrument == instrument }
      if (market != null) selected += market
      else notes += "${instrument.name()}: not checked, because the venue does not list it"
    }
    for (type in InstrumentType.entries.filter { it in config.instrumentTypes }) {
      if (selected.any { it.instrument.type == type }) continue
      val market = best(catalogue.filter { it.instrument.type == type }).firstOrNull() ?: continue
      selected += market
      if (!market.trading)
          notes +=
              "$type: ${market.instrument.name()} is checked although its status is " +
                  "${market.status}, because the venue lists no market of that kind that " +
                  "is trading"
    }
    return VenueMarketSelection(selected, catalogue, notes)
  }

  /** [markets], the one a run would sooner check in first. */
  fun best(markets: List<VenueMarket>): List<VenueMarket> = markets.sortedByDescending { score(it) }

  private fun score(market: VenueMarket): Int {
    val base = market.instrument.base
    val quote = market.instrument.quote
    var score = 0
    if (market.trading) score += 1_000_000
    if (base in PREFERRED_BASES && quote in PREFERRED_QUOTES) score += 100_000
    if (base in PREFERRED_BASES) score += 10_000
    if (base == "BTC") score += 5_000
    if (base == "ETH") score += 3_000
    if (quote in PREFERRED_QUOTES) score += 1_000
    if (quote == "USDT") score += 500
    if (quote == "USDC") score += 300
    score += VenueCall.entries.count { market.has(it) }
    return score
  }
}

/**
 * Markets that can share a stream of [kind] with [market], the best first: of its stream group,
 * with the stream, and not itself.
 */
internal fun <T> streamMates(
    kind: VenueStreamKind<T>,
    market: VenueMarket,
    venue: Venue,
    catalogue: List<VenueMarket>,
): List<VenueMarket> =
    VenueMarketSelector.best(
        catalogue.filter {
          it.streamGroup == market.streamGroup &&
              it.instrument != market.instrument &&
              kind.offeredBy(venue, it)
        })
