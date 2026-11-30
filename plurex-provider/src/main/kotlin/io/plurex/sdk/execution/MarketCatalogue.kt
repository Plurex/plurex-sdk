package io.plurex.sdk.execution

import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A host's markets, held in memory, for a host that serves [ExecutionHost.listMarkets] and
 * [ExecutionHost.getMarket] itself.
 *
 * The markets are loaded on first use, and again by the first call that arrives once
 * [refreshInterval] has passed. A reload that fails leaves the markets already held in place, and
 * the next call tries again; a first load that fails throws what the loader threw.
 *
 * A catalogue can be given markets to start with, such as those its caller kept from an earlier
 * run. It then has markets before any load succeeds, so a host started while its exchange cannot be
 * reached still lists and finds them, and a first load that fails throws nothing. They are never
 * taken as fresh: the first use still loads, and what it loads replaces them. [onLoaded] is told
 * each load's markets as the catalogue takes them, for a caller to keep.
 *
 * Markets are listed by kind of instrument, spot first, then by base, by quote and by what else
 * tells two instruments apart. Two markets with one instrument are held as the last of them.
 */
class MarketCatalogue(
    private val refreshInterval: Duration = 1.hours,
    private val pageSize: Int = 100,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /** The markets to hold until the first load that succeeds. Empty is none. */
    startWith: List<Market> = emptyList(),
    /**
     * Told the markets of each load that succeeds, in the order they are listed in. Keeping them is
     * its caller's own business: what it throws is not the load's failure, and is not passed on.
     */
    private val onLoaded: suspend (List<Market>) -> Unit = {},
    private val load: suspend () -> List<Market>,
) {
  init {
    require(pageSize > 0) { "A page holds at least one market" }
  }

  /** [loadedAt] is null for the markets a catalogue started with, which no load of its own gave. */
  private class Held(val markets: List<Market>, val loadedAt: TimeMark?) {
    val byInstrument = markets.associateBy { it.instrument }
  }

  private val mutex = Mutex()
  private var held: Held? = startWith.takeIf { it.isNotEmpty() }?.let { Held(listed(it), null) }

  /**
   * One page of the markets [query] selects. A base or a quote is matched exactly; types select a
   * market of any of them, and none selects every type; a search is split on whitespace, and a
   * market is selected when every word is in its [Instrument.name], whatever the case.
   */
  suspend fun list(query: MarketsQuery = MarketsQuery(), cursor: String? = null): Page<Market> {
    val after = cursor?.let { cursorKey(it) }
    val words = query.search?.split(WHITESPACE)?.filter { it.isNotBlank() }.orEmpty()
    val selected =
        current()
            .markets
            .asSequence()
            .filter { market ->
              val instrument = market.instrument
              (query.base == null || instrument.base == query.base) &&
                  (query.quote == null || instrument.quote == query.quote) &&
                  (query.types.isEmpty() || instrument.type in query.types) &&
                  words.all { instrument.name().contains(it, ignoreCase = true) }
            }
            .filter { after == null || ORDER.compare(it.instrument.key(), after) > 0 }
            .take(pageSize + 1)
            .toList()
    val items = selected.take(pageSize)
    val next = if (selected.size > pageSize) items.last().instrument.key().toCursor() else null
    return Page(items, next)
  }

  suspend fun get(instrument: Instrument): Market =
      current().byInstrument[instrument]
          ?: throw ExecutionHostException(
              ExecutionError(ErrorCodes.NOT_FOUND, "The host has no market $instrument"))

  private suspend fun current(): Held =
      mutex.withLock {
        val now = held
        if (now?.loadedAt != null && now.loadedAt.elapsedNow() < refreshInterval) return now
        val loaded =
            try {
              load()
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              return now ?: throw e
            }
        val taken = Held(listed(loaded), timeSource.markNow()).also { held = it }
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
  private fun listed(markets: List<Market>): List<Market> =
      markets.associateBy { it.instrument.key() }.toSortedMap(ORDER).values.toList()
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
