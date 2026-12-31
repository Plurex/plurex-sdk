package io.plurex.sdk.execution

import java.util.Base64
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A host's markets, held in memory. Use it in a host that serves [ExecutionHost.listMarkets] and
 * [ExecutionHost.getMarket] itself. [InstrumentCatalogue] describes how it works.
 */
class MarketCatalogue(
    refreshInterval: Duration = 1.hours,
    pageSize: Int = 100,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** The markets to hold until the first successful load. Empty means none. */
    startWith: List<Market> = emptyList(),
    /**
     * Called with the markets of each successful load, in the order they are listed, so that the
     * caller can store them. If it throws, the load still succeeds and the exception is not passed
     * on.
     */
    onLoaded: suspend (List<Market>) -> Unit = {},
    /**
     * The coroutine context the background refresh runs in. If it has a job, the refresh stops when
     * that job ends.
     */
    context: CoroutineContext = Dispatchers.Default,
    load: suspend () -> List<Market>,
) :
    InstrumentCatalogue<Market>(
        owner = "host",
        instrumentOf = { it.instrument },
        refreshInterval = refreshInterval,
        pageSize = pageSize,
        timeSource = timeSource,
        startWith = startWith,
        onLoaded = onLoaded,
        context = context,
        load = load,
    )

/**
 * Markets held in memory, one for each instrument. Use [MarketCatalogue] for a host's markets, and
 * [io.plurex.sdk.execution.venue.VenueMarketCatalogue] for a venue's.
 *
 * [refresh] loads the markets. From then until [close], they are loaded again in the background
 * each time the refresh interval has passed. [list] and [get] only read the markets that are held.
 * They never load markets or wait for a load. Until there are markets to read, they are refused
 * with [ErrorCodes.UNAVAILABLE]. The host or venue implements its `refreshMarkets` by calling
 * [refresh], which is how the markets are first loaded. The provider plugin closes the catalogue
 * when the plugin itself is closed.
 *
 * If a refresh fails, the markets already held are kept. The load is tried again after one second,
 * and then after waits that double each time, up to one minute. A refresh that has not finished
 * within [REFRESH_LIMIT] has failed.
 *
 * Markets are kept through failed refreshes only for a limited time: two refresh intervals from
 * when they were loaded, and at least [SHORTEST_HOLD]. Once they are older than that, every call is
 * refused with [ErrorCodes.UNAVAILABLE] until a refresh succeeds, because their rules are too old
 * to list or to check an order against. As soon as a refresh succeeds, its markets are served.
 *
 * A catalogue can be given markets to start with, such as those its caller saved from an earlier
 * run. These can be read before any load succeeds. If [refresh] is then called while the exchange
 * cannot be reached, it throws, but the starting markets can still be read and the load is tried
 * again in the background. Starting markets are never treated as fresh, so [refresh] always loads
 * new ones. Their age is not known, so they are kept for the same limited time, counted from when
 * the catalogue was made. The markets of each successful load are passed to the caller, so that the
 * caller can save them.
 *
 * Markets are sorted by the type of instrument, spot first, then by base, then by quote, and then
 * by expiry, strike and right where an instrument has them. When two markets have the same
 * instrument, only the last one is kept.
 */
abstract class InstrumentCatalogue<M : Any>
internal constructor(
    /** Who the markets belong to, "host" or "venue". It is used in error messages. */
    private val owner: String,
    private val instrumentOf: (M) -> Instrument,
    private val refreshInterval: Duration,
    private val pageSize: Int,
    private val timeSource: TimeSource,
    startWith: List<M>,
    private val onLoaded: suspend (List<M>) -> Unit,
    context: CoroutineContext,
    private val load: suspend () -> List<M>,
) : AutoCloseable {
  init {
    require(pageSize > 0) { "A page holds at least one market" }
    require(refreshInterval.isPositive()) { "Markets are refreshed at a positive interval" }
  }

  /**
   * [heldSince] is when the markets were loaded, or when the catalogue was made for the markets it
   * started with.
   */
  private inner class Held(val markets: List<M>, val heldSince: TimeMark, val loaded: Boolean) {
    val byInstrument = markets.associateBy(instrumentOf)
  }

  /** How long markets are kept through failed refreshes. */
  private val longestHold: Duration = maxOf(refreshInterval * 2, SHORTEST_HOLD)

  @Volatile
  private var held: Held? =
      startWith
          .takeIf { it.isNotEmpty() }
          ?.let { Held(listed(it), timeSource.markNow(), loaded = false) }

  /** The error the last load failed with, or null when the last load succeeded. */
  @Volatile private var failure: Throwable? = null

  /** Locked while the markets are being loaded, so that two loads never run at once. */
  private val loading = Mutex()
  private val job = SupervisorJob(context[Job])
  private val scope = CoroutineScope(context + job)
  private var refreshing: Job? = null

  /**
   * Receives a signal when a load made by [refresh] fails, so that the background refresh tries
   * again without waiting for the interval.
   */
  private val failedWhenAsked = Channel<Unit>(Channel.CONFLATED)

  /**
   * Loads the markets, unless the markets held were loaded within the last [maxAge]. From then on
   * they are kept fresh in the background. [Duration.INFINITE] accepts any markets that were loaded
   * and are not too old to use. The markets a catalogue was given to start with do not count,
   * because they were never loaded. Two calls never load at once. The second waits, and then loads
   * only if the markets the first one loaded are too old for it.
   *
   * If the load fails, this throws its error. Markets that are held are kept, and the load is tried
   * again in the background. When none are held, nothing is tried in the background, and the next
   * call loads again.
   */
  suspend fun refresh(maxAge: Duration) {
    loading.withLock {
      val now = held
      val failed =
          if (now != null && now.loaded && now.heldSince.elapsedNow() <= minOf(maxAge, longestHold))
              null
          else {
            loadOnce(REFRESH_LIMIT)
            failure?.also { failedWhenAsked.trySend(Unit) }
          }
      if (refreshing == null && held != null) refreshing = scope.launch { keepFresh() }
      // A load that ran out of time throws a cancellation. Report it as a failed load, so that it
      // does not cancel the caller.
      if (failed is CancellationException) throw unavailable("was not loaded in $REFRESH_LIMIT")
      if (failed != null) throw failed
    }
  }

  /** Stops the background refresh. The markets held can be read until they are too old to use. */
  override fun close() = job.cancel()

  /**
   * One page of the markets that [query] selects. A base or a quote must match exactly. A market
   * matches when its type is any of the given types, or when no types are given. A search is split
   * on whitespace, and selects a market when every word is in its [Instrument.name], ignoring case.
   */
  fun list(query: MarketsQuery = MarketsQuery(), cursor: String? = null): Page<M> {
    val after = cursor?.let { cursorKey(it) }
    val words = query.search?.split(WHITESPACE)?.filter { it.isNotBlank() }.orEmpty()
    val selected =
        usable()
            .markets
            .asSequence()
            .filter { market ->
              val instrument = instrumentOf(market)
              (query.base == null || instrument.base == query.base) &&
                  (query.quote == null || instrument.quote == query.quote) &&
                  (query.types.isEmpty() || instrument.type in query.types) &&
                  words.all { instrument.name().contains(it, ignoreCase = true) }
            }
            .filter { after == null || ORDER.compare(instrumentOf(it).key(), after) > 0 }
            .take(pageSize + 1)
            .toList()
    val items = selected.take(pageSize)
    val next = if (selected.size > pageSize) instrumentOf(items.last()).key().toCursor() else null
    return Page(items, next)
  }

  fun get(instrument: Instrument): M =
      usable().byInstrument[instrument]
          ?: throw ExecutionHostException(
              ExecutionError(ErrorCodes.NOT_FOUND, "The $owner has no market ${instrument.name()}"))

  private fun usable(): Held {
    val now = held ?: throw unavailable("has not been loaded yet")
    if (now.heldSince.elapsedNow() > longestHold)
        throw unavailable("is too old to use and cannot be read again yet")
    return now
  }

  private fun unavailable(why: String) =
      ExecutionHostException(
          ExecutionError(ErrorCodes.UNAVAILABLE, "The $owner's list of markets $why"), failure)

  /**
   * Loads the markets again each time the refresh interval has passed since they were last loaded,
   * whether by this function or by [refresh].
   */
  private suspend fun keepFresh() {
    var retry = FIRST_RETRY
    var due = refreshInterval
    while (true) {
      val before = held
      if (failure == null) {
        retry = FIRST_RETRY
        if (withTimeoutOrNull(due) { failedWhenAsked.receive() } != null) {
          due = refreshInterval - (held?.heldSince?.elapsedNow() ?: Duration.ZERO)
          continue
        }
      } else {
        delay(minOf(retry, refreshInterval))
        retry = minOf(retry * 2, LONGEST_RETRY)
      }
      due = refreshInterval
      loading.withLock {
        val now = held
        // A call to [refresh] loaded the markets in the meantime, so the interval counts from that
        // load.
        if (now !== before && now != null) due = refreshInterval - now.heldSince.elapsedNow()
        else loadOnce(REFRESH_LIMIT)
      }
    }
  }

  /**
   * Loads the markets once, and records in [failure] whether it worked. It throws only when its own
   * coroutine is cancelled. Any other error counts as a failed load, even running out of memory. If
   * this threw such an error, the background refresh would stop.
   */
  private suspend fun loadOnce(limit: Duration) {
    val taken =
        tried(limit) { Held(listed(load()), timeSource.markNow(), loaded = true) }
            .getOrElse {
              failure = it
              return
            }
    held = taken
    failure = null
    // If [onLoaded] fails, the markets are held all the same.
    tried(limit) { onLoaded(taken.markets) }
  }

  /**
   * Returns the result of [work], or the error it failed with. If [work] is cancelled but the
   * caller is not, that also counts as a failure of [work].
   */
  private suspend fun <T> tried(limit: Duration, work: suspend () -> T): Result<T> =
      try {
        Result.success(withTimeout(limit) { work() })
      } catch (e: Throwable) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
      }

  /** Sorts the markets and keeps one for each key. The key covers every field of an instrument. */
  private fun listed(markets: List<M>): List<M> =
      markets.associateBy { instrumentOf(it).key() }.toSortedMap(ORDER).values.toList()

  companion object {
    /**
     * The shortest time that markets are kept through failed refreshes, however short the refresh
     * interval is. This way, calls are not refused when an exchange cannot be reached for a moment.
     */
    val SHORTEST_HOLD: Duration = 2.minutes

    /**
     * How long one refresh has to load the markets. The caller's `onLoaded` then has the same time
     * to handle them. The limit stops either one from blocking the background refresh for ever.
     */
    val REFRESH_LIMIT: Duration = 2.minutes

    private val FIRST_RETRY = 1.seconds
    private val LONGEST_RETRY = 1.minutes
  }
}

/** A market's place in the listing: its type, base and quote, and then its full type name. */
private data class Key(val type: Int, val base: String, val quote: String, val rest: String)

private val ORDER: Comparator<Key> =
    compareBy<Key> { it.type }.thenBy { it.base }.thenBy { it.quote }.thenBy { it.rest }

/** Any whitespace, including the wide space of Chinese and Japanese keyboards. */
private val WHITESPACE = Regex("[\\s\\p{Z}]+")

private const val CURSOR_DELIMITER = "\n"

private fun Instrument.key() = Key(type.ordinal, base, quote, typeName())

/** The cursor is the key of the last market on the page. The next page starts after it. */
private fun Key.toCursor(): String =
    Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(
            listOf(type, base, quote, rest).joinToString(CURSOR_DELIMITER).toByteArray())

private fun cursorKey(cursor: String): Key {
  val parts =
      try {
        String(Base64.getUrlDecoder().decode(cursor)).split(CURSOR_DELIMITER)
      } catch (e: IllegalArgumentException) {
        emptyList()
      }
  val type = parts.firstOrNull()?.toIntOrNull()
  if (parts.size != 4 || type == null) throw notACursor()
  return Key(type, parts[1], parts[2], parts[3])
}
