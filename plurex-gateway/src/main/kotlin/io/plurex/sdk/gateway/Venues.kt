package io.plurex.sdk.gateway

import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venues.v1.Venue as VenueP
import kotlin.coroutines.cancellation.CancellationException

/** One venue a gateway offers: the venue, as it described itself at start, and where it is from. */
class OfferedVenue(
    val execution: ExecutionVenue,
    val described: Venue,
    val contract: VenueP,
    val plugin: String,
)

/** The venues a gateway offers, by ID. They are gathered once, at start, and do not change. */
class GatewayVenues private constructor(private val byId: Map<String, OfferedVenue>) {
  /** Every venue, in the order of their IDs. */
  val all: List<OfferedVenue> = byId.values.toList()

  operator fun get(venueId: String): OfferedVenue? = byId[venueId]

  companion object {
    /** No venue: what a gateway offers when no plugin adds one. */
    val NONE = GatewayVenues(emptyMap())

    /**
     * Asks every source of venues of every plugin for its venues. A plugin that fails to list them,
     * a venue whose description the contract cannot carry, and two venues with one ID each stop the
     * gateway, named.
     */
    suspend fun gather(plugins: List<Plugin>): GatewayVenues {
      val rules = ContractRules()
      val byId = sortedMapOf<String, OfferedVenue>()
      for (plugin in plugins) {
        for (source in plugin.venueSources) {
          val offered =
              try {
                source.venues().map { venue ->
                  val described = venue.venue
                  OfferedVenue(venue, described, described.toContract(), plugin.name)
                }
              } catch (e: CancellationException) {
                throw e
              } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                throw GatewayStartException(
                    "The plugin ${plugin.name} could not list its venues: $e", e)
              }
          for (venue in offered) {
            val faults = rules.broken(venue.contract)
            if (faults.isNotEmpty())
                throw GatewayStartException(
                    "The plugin ${plugin.name} describes its venue ${venue.described.id} in a " +
                        "way the contract cannot carry: " +
                        faults.joinToString("; ") { "${it.path}: ${it.message}" })
            val other = byId.put(venue.described.id, venue)
            if (other != null)
                throw GatewayStartException(
                    "Two venues have the ID ${venue.described.id}: one from ${other.plugin}, " +
                        "one from ${plugin.name}")
          }
        }
      }
      return GatewayVenues(byId)
    }
  }
}
