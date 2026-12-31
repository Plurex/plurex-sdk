package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.InstrumentCatalogue
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers

/**
 * A venue's markets, held in memory. Use it in a venue that serves [ExecutionVenue.listMarkets] and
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
     * Called with the markets of each successful load, in the order they are listed, so that the
     * caller can store them. If it throws, the load still succeeds and the exception is not passed
     * on.
     */
    onLoaded: suspend (List<VenueMarket>) -> Unit = {},
    /**
     * The coroutine context the background refresh runs in. If it has a job, the refresh stops when
     * that job ends.
     */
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
