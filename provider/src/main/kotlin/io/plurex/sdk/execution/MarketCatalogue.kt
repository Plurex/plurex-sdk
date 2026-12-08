package io.plurex.sdk.execution

import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
        load = load,
    )

/**
 * Markets held in memory, one for each instrument. [MarketCatalogue] is the version for a host's
 * markets, and [io.plurex.sdk.execution.venue.VenueMarketCatalogue] the version for a venue's.
 *
 * The markets are loaded on first use, and loaded again by the first call after the refresh
 * interval has passed. If a reload fails, the markets already held stay in place and the next call
 * tries again. If the first load fails, it throws what the loader threw.
 *
 * Markets are held through failed reloads for a bounded time: two refresh intervals from when they
 * were loaded, and never less than [SHORTEST_HOLD]. Once they are older than that and a reload
 * fails, the call is refused with [ErrorCodes.UNAVAILABLE], and so is every call until a reload
 * succeeds: rules that old are not ones to list or to check an order against. The first reload that
 * succeeds is served, with nothing else to be done. This holds for whatever reads the catalogue,
 * [list] and [get] alike.
 *
 * A catalogue can be given markets to start with, such as those its caller saved from an earlier
 * run. It then has markets before any load succeeds: if it starts while its exchange cannot be
 * reached, it still lists and finds them, and a failed first load throws nothing. Starting markets
 * are never treated as fresh: the first use still loads, and what it loads replaces them. Their age
 * is not known, so they are held for the same bounded time from when the catalogue was made. The
 * markets of each load are passed to the caller as the catalogue takes them, so the caller can save
 * them.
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
    private val load: suspend () -> List<M>,
) {
  init {
    require(pageSize > 0) { "A page holds at least one market" }
  }

  /**
   * [heldSince] is when the markets were loaded, or when the catalogue was made for the markets it
   * started with. [loaded] is false for those, which no load of its own gave.
   */
  private inner class Held(val markets: List<M>, val heldSince: TimeMark, val loaded: Boolean) {
    val byInstrument = markets.associateBy(instrumentOf)
  }

  /** How long markets are held through failed reloads. */
  private val longestHold: Duration = maxOf(refreshInterval * 2, SHORTEST_HOLD)

  private val mutex = Mutex()
  private var held: Held? =
      startWith.takeIf { it.isNotEmpty() }?.let { Held(listed(it), timeSource.markNow(), false) }

  /**
   * One page of the markets that [query] selects. A base or a quote must match exactly. Types
   * select markets of any of the given types, and no types selects every type. A search is split on
   * whitespace, and selects a market when every word is in its [Instrument.name], ignoring case.
   */
  suspend fun list(query: MarketsQuery = MarketsQuery(), cursor: String? = null): Page<M> {
    val after = cursor?.let { cursorKey(it) }
    val words = query.search?.split(WHITESPACE)?.filter { it.isNotBlank() }.orEmpty()
    val selected =
        current()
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

  suspend fun get(instrument: Instrument): M =
      current().byInstrument[instrument]
          ?: throw ExecutionHostException(
              ExecutionError(ErrorCodes.NOT_FOUND, "The $owner has no market $instrument"))

  private suspend fun current(): Held =
      mutex.withLock {
        val now = held
        if (now != null && now.loaded && now.heldSince.elapsedNow() < refreshInterval) return now
        val loaded =
            try {
              load()
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              if (now == null) throw e
              if (now.heldSince.elapsedNow() > longestHold)
                  throw ExecutionHostException(
                      ExecutionError(
                          ErrorCodes.UNAVAILABLE,
                          "The $owner's list of markets is too old to use and cannot be read " +
                              "again yet"),
                      e)
              return now
            }
        val taken = Held(listed(loaded), timeSource.markNow(), true).also { held = it }
        try {
          onLoaded(taken.markets)
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          // The markets are held whatever became of the caller's copy of them.
        }
        taken
      }

  /** Sorted and made distinct by key: the key says everything an instrument is. */
  private fun listed(markets: List<M>): List<M> =
      markets.associateBy { instrumentOf(it).key() }.toSortedMap(ORDER).values.toList()

  companion object {
    /**
     * The least time markets are held through failed reloads, however short the refresh interval:
     * an exchange that is away for a moment refuses nobody.
     */
    val SHORTEST_HOLD: Duration = 2.minutes
  }
}

/** Where a market stands in the listing: its type, its base, its quote, and the rest of it. */
private data class Key(val type: Int, val base: String, val quote: String, val rest: String)

private val ORDER: Comparator<Key> =
    compareBy<Key> { it.type }.thenBy { it.base }.thenBy { it.quote }.thenBy { it.rest }

private val WHITESPACE = Regex("\\s+")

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
