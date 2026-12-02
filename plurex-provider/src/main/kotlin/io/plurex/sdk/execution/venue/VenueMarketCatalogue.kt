package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.InstrumentCatalogue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource

/**
 * A venue's markets, held in memory, for a venue that serves [ExecutionVenue.listMarkets] and
 * [ExecutionVenue.getMarket] itself. What it does is [InstrumentCatalogue]'s, so a venue's markets
 * are listed, searched and paged as a host's are.
 */
class VenueMarketCatalogue(
    refreshInterval: Duration = 1.hours,
    pageSize: Int = 100,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** The markets to hold until the first load that succeeds. Empty is none. */
    startWith: List<VenueMarket> = emptyList(),
    /**
     * Told the markets of each load that succeeds, in the order they are listed in. Keeping them is
     * its caller's own business: what it throws is not the load's failure, and is not passed on.
     */
    onLoaded: suspend (List<VenueMarket>) -> Unit = {},
    load: suspend () -> List<VenueMarket>,
) :
    InstrumentCatalogue<VenueMarket>(
        owner = "venue",
        instrumentOf = { it.instrument },
        refreshInterval = refreshInterval,
        pageSize = pageSize,
        timeSource = timeSource,
        startWith = startWith,
        onLoaded = onLoaded,
        load = load,
    )
