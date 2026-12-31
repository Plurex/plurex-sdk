package io.plurex.sdk.conformance

import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueMarket

/**
 * The markets a venue's run checks in, every market the venue lists, and notes about the choice.
 */
internal data class VenueMarketSelection(
    val markets: List<VenueMarket>,
    val catalogue: List<VenueMarket>,
    val notes: List<String>,
)

/**
 * Picks the markets a venue's run checks in. It takes each requested market that the venue lists,
 * and one more for each kind of instrument that those do not include. It prefers a market that is
 * trading, then one of the most traded assets, then one that supports more calls. A busy market is
 * best because the checks wait for streams to send updates.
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

  /** Sorts [markets] so that the ones a run prefers come first. */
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
 * Other markets that can share a stream of [kind] with [market], the best first. They are in the
 * same stream group and support that stream.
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
