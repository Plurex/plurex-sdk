package io.plurex.sdk.gateway

import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venues.v1.Venue as VenueP

/**
 * One venue that a gateway offers: the venue, its description from when it was asked, and the
 * plugin it came from.
 */
class OfferedVenue(
    val execution: ExecutionVenue,
    val described: Venue,
    val contract: VenueP,
    val plugin: String,
)

/**
 * The venues that a gateway offers, by ID. Venues are only ever added: [GatewaySources] adds a
 * source's venues when the source answers, and a listed venue does not change and is never removed.
 * The public constructor makes an empty list, for a gateway with no venues.
 */
class GatewayVenues internal constructor(private val waiting: () -> List<Waiting>) {
  constructor() : this({ emptyList() })

  private class Listed(val all: List<OfferedVenue>, val byId: Map<String, OfferedVenue>)

  private val rules = ContractRules()
  @Volatile private var listed = Listed(emptyList(), emptyMap())

  /**
   * Every venue, in the order they were added. Venues that are added together are in order of ID,
   * and come after every venue that was there before. A venue never changes its place, and the
   * cursors of `ListVenues` depend on that.
   */
  val all: List<OfferedVenue>
    get() = listed.all

  operator fun get(venueId: String): OfferedVenue? = listed.byId[venueId]

  /**
   * The venue [venueId], which a call asks for. When it is not listed, this throws with
   * `NOT_FOUND`, or with `UNAVAILABLE` while a plugin has yet to list its venues, as [notListed]
   * describes.
   */
  internal fun required(venueId: String): OfferedVenue {
    // Read the waiting plugins before looking for the venue. A plugin's venues are listed before it
    // stops waiting. So if no plugin was waiting and the venue is still not found, it will not be
    // added later.
    val waiting = waiting()
    return this[venueId]
        ?: throw notListed(
            "This gateway offers no venue $venueId",
            "The venue $venueId is not listed on this gateway yet.",
            "venues",
            waiting)
  }

  /**
   * Adds all of [offered] and returns null, or adds none and returns the reason. A venue is refused
   * when the contract cannot carry its description, or when another venue has its ID. The reason
   * names the venue.
   */
  @Synchronized
  internal fun add(offered: List<OfferedVenue>): String? {
    val byId = listed.byId.toMutableMap()
    for (venue in offered) {
      val faults = rules.broken(venue.contract)
      if (faults.isNotEmpty())
          return "The plugin ${venue.plugin} describes its venue ${venue.described.id} in a way " +
              "the contract cannot carry: " +
              faults.joinToString("; ") { "${it.path}: ${it.message}" }
      val other = byId.put(venue.described.id, venue)
      if (other != null)
          return "Two venues have the ID ${venue.described.id}: one from ${other.plugin}, one " +
              "from ${venue.plugin}"
    }
    listed = Listed(listed.all + offered.sortedBy { it.described.id }, byId)
    return null
  }
}
