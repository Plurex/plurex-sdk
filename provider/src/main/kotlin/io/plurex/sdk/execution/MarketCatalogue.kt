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
 * A host's markets, held in memory, for a host that serves [ExecutionHost.listMarkets] and
 * [ExecutionHost.getMarket] itself. It works as [InstrumentCatalogue] describes.
 */
class MarketCatalogue(
    refreshInterval: Duration = 1.hours,
    pageSize: Int = 100,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** The markets to hold until the first successful load. Empty means none. */
    startWith: List<Market> = emptyList(),
    /**
     * Called with the markets of each successful load, in the order they are listed. Storing them
     * is up to the caller; anything it throws does not fail the load, and is not passed on.
     */
    onLoaded: suspend (List<Market>) -> Unit = {},
    /** What the markets are refreshed in. A job in it that ends, ends the refreshing. */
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
 * Markets held in memory, one for each instrument. [MarketCatalogue] is the version for a host's
 * markets, and [io.plurex.sdk.execution.venue.VenueMarketCatalogue] the version for a venue's.
 *
 * [refresh] loads the markets. From then until [close], they are loaded again each time the refresh
 * interval has passed, in the background. [list] and [get] only read what is held: neither ever
 * loads, or waits for a load. Before there are markets to read, they are refused with
 * [ErrorCodes.UNAVAILABLE]. The host or the venue the markets are of passes its `refreshMarkets` to
 * [refresh], which is how they are first loaded, and the provider plugin closes the catalogue when
 * it is closed.
 *
 * If a refresh fails, the markets already held stay in place, and the load is tried again after a
 * second, then after waits that double, up to a minute. A refresh that has not ended in
 * [REFRESH_LIMIT] has failed.
 *
 * Markets are held through failed refreshes for a bounded time: two refresh intervals from when
 * they were loaded, and never less than [SHORTEST_HOLD]. Once they are older than that, every call
 * is refused with [ErrorCodes.UNAVAILABLE] until a refresh succeeds: rules that old are not ones to
 * list or to check an order against. The first refresh that succeeds is served, with nothing else
 * to be done.
 *
 * A catalogue can be given markets to start with, such as those its caller saved from an earlier
 * run. It then has markets before any load succeeds: if [refresh] is called while its exchange
 * cannot be reached, it throws, the markets can be read, and the load is tried again as a failed
 * refresh is. Starting markets are never treated as fresh: [refresh] always loads over them. Their
 * age is not known, so they are held for the same bounded time from when the catalogue was made.
 * The markets of each load are passed to the caller as the catalogue takes them, so the caller can
 * save them.
 *
 * Markets are sorted by kind of instrument, spot first, then by base, by quote, and by whatever
 * else tells two instruments apart. When two markets have the same instrument, only the last one is
 * kept.
 */
abstract class InstrumentCatalogue<M : Any>
internal constructor(
    /** Whose markets these are, a host's or a venue's, for saying that it has no such market. */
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

  /** How long markets are held through failed refreshes. */
  private val longestHold: Duration = maxOf(refreshInterval * 2, SHORTEST_HOLD)

  @Volatile
  private var held: Held? =
      startWith
          .takeIf { it.isNotEmpty() }
          ?.let { Held(listed(it), timeSource.markNow(), loaded = false) }

  /** What the last load failed with, or null when it did not. */
  @Volatile private var failure: Throwable? = null

  /** Held while the markets are being loaded, so that two loads never run at once. */
  private val loading = Mutex()
  private val job = SupervisorJob(context[Job])
  private val scope = CoroutineScope(context + job)
  private var refreshing: Job? = null

  /** Told when a load that was asked for fails, so that it is tried again before the interval. */
  private val failedWhenAsked = Channel<Unit>(Channel.CONFLATED)

  /**
   * Loads the markets, unless the ones held were loaded no longer ago than [maxAge], and keeps them
   * fresh from then on. [Duration.INFINITE] accepts any that were loaded and can still be listed;
   * markets the catalogue was given to start with were never loaded. Two calls never load at once:
   * the second waits, and then loads only if what the first loaded is older than it accepts.
   *
   * Throws what the load failed with. Markets that are held stay as they were, and the load is
   * tried again in the background. When none are held, nothing is tried in the background, and the
   * next call loads again.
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
      // A load that ran out of time is a failure of it, and not the end of whoever called.
      if (failed is CancellationException) throw unavailable("was not loaded in $REFRESH_LIMIT")
      if (failed != null) throw failed
    }
  }

  /** Ends the refreshing. The markets held can be read until they are too old to use. */
  override fun close() = job.cancel()

  /**
   * One page of the markets that [query] selects. A base or a quote must match exactly. Types
   * select markets of any of the given types, and no types selects every type. A search is split on
   * whitespace, and selects a market when every word is in its [Instrument.name], ignoring case.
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
   * by this or by [refresh].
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
        // Loaded meanwhile because someone asked: the interval counts from then.
        if (now !== before && now != null) due = refreshInterval - now.heldSince.elapsedNow()
        else loadOnce(REFRESH_LIMIT)
      }
    }
  }

  /**
   * Loads once, and says in [failure] how it went. It throws only when it is itself ended. What
   * goes wrong otherwise is a load that failed, whatever it is, running out of memory included: a
   * refresh that threw would be the last one.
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
    // The markets are held whatever becomes of the caller's copy of them.
    tried(limit) { onLoaded(taken.markets) }
  }

  /** What [work] gives, or what it failed with. A cancellation of its own is a failure of it. */
  private suspend fun <T> tried(limit: Duration, work: suspend () -> T): Result<T> =
      try {
        Result.success(withTimeout(limit) { work() })
      } catch (e: Throwable) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
      }

  /** Sorted and made distinct by key: the key says everything an instrument is. */
  private fun listed(markets: List<M>): List<M> =
      markets.associateBy { instrumentOf(it).key() }.toSortedMap(ORDER).values.toList()

  companion object {
    /**
     * The least time markets are held through failed refreshes, however short the refresh interval:
     * an exchange that is away for a moment refuses nobody.
     */
    val SHORTEST_HOLD: Duration = 2.minutes

    /**
     * How long one refresh has to load, and then how long the caller has to take what was loaded,
     * so that neither ends the refreshing by hanging.
     */
    val REFRESH_LIMIT: Duration = 2.minutes

    private val FIRST_RETRY = 1.seconds
    private val LONGEST_RETRY = 1.minutes
  }
}

/** Where a market stands in the listing: its type, its base, its quote, and the rest of it. */
private data class Key(val type: Int, val base: String, val quote: String, val rest: String)

private val ORDER: Comparator<Key> =
    compareBy<Key> { it.type }.thenBy { it.base }.thenBy { it.quote }.thenBy { it.rest }

/** Any space, the wide one of Chinese and Japanese keyboards too. */
private val WHITESPACE = Regex("[\\s\\p{Z}]+")

private const val CURSOR_DELIMITER = "\n"

private fun Instrument.key() = Key(type.ordinal, base, quote, typeName())

/** The cursor is the key of the last market of the page, and the next page is what follows it. */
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
