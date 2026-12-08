package io.plurex.sdk.gateway

import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venues.v1.Venue as VenueP

/**
 * One venue a gateway offers: the venue, as it described itself when asked, and where it is from.
 */
class OfferedVenue(
    val execution: ExecutionVenue,
    val described: Venue,
    val contract: VenueP,
    val plugin: String,
)

/**
 * The venues a gateway offers, by ID. They only grow: the venues of a source are added when it
 * answers, which [GatewaySources] sees to, and a venue that is listed does not change and does not
 * leave. Made as it is here, it has no venue: what a gateway offers when no plugin adds one.
 */
class GatewayVenues internal constructor(private val waiting: () -> List<Waiting>) {
  constructor() : this({ emptyList() })

  private class Listed(val all: List<OfferedVenue>, val byId: Map<String, OfferedVenue>)

  private val rules = ContractRules()
  @Volatile private var listed = Listed(emptyList(), emptyMap())

  /**
   * Every venue, in the order they were added: the venues of one addition are in the order of their
   * IDs, and come after every venue that was there before. A venue keeps its place, which is what a
   * cursor of `ListVenues` counts on.
   */
  val all: List<OfferedVenue>
    get() = listed.all

  operator fun get(venueId: String): OfferedVenue? = listed.byId[venueId]

  /**
   * The venue [venueId], which a call asks for. One that is not listed is refused: with
   * `NOT_FOUND`, or with `UNAVAILABLE` while a plugin has yet to list its venues, as [notListed]
   * says.
   */
  internal fun required(venueId: String): OfferedVenue {
    // Who is waiting is read first: a venue is listed before its plugin stops waiting, so a venue
    // that is not found once nobody was waiting is not coming.
    val waiting = waiting()
    return this[venueId]
        ?: throw notListed(
            "This gateway offers no venue $venueId",
            "The venue $venueId is not listed on this gateway yet.",
            "venues",
            waiting)
  }

  /**
   * Adds [offered], all of them or none, and answers null; or adds nothing and answers why. A venue
   * whose description the contract cannot carry, and a venue with the ID of another, are each
   * refused, named.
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
