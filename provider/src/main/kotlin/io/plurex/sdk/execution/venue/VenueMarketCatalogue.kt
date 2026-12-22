package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.InstrumentCatalogue
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers

/**
 * A venue's markets, held in memory, for a venue that serves [ExecutionVenue.listMarkets] and
 * [ExecutionVenue.getMarket] itself. It behaves as [InstrumentCatalogue] does, so a venue's markets
 * are listed, searched and paged the same way as a host's.
 */
class VenueMarketCatalogue(
    refreshInterval: Duration = 1.hours,
    pageSize: Int = 100,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** The markets to hold until the first successful load. Empty means none. */
    startWith: List<VenueMarket> = emptyList(),
    /**
     * Called with the markets of each successful load, in the order they are listed. Storing them
     * is up to the caller; anything it throws does not fail the load, and is not passed on.
     */
    onLoaded: suspend (List<VenueMarket>) -> Unit = {},
    /** What the markets are refreshed in. A job in it that ends, ends the refreshing. */
    context: CoroutineContext = Dispatchers.Default,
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
        context = context,
        load = load,
    )
