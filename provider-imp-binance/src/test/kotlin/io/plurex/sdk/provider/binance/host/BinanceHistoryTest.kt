package io.plurex.sdk.provider.binance.host

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.ListingCursors
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class BinanceHistoryTest {
  private val cursors = ListingCursors("test-history", size = 3)

  /**
   * A listing of 25 rows, numbered in the order they were created. The time of each is its number
   * times ten.
   */
  private val rows = (1L..25L).map { Dated(it, time = it * 10, id = it.toString()) }

  private fun codeOf(block: suspend () -> Unit): String? =
      (runCatching { runBlocking { block() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @Test
  fun `a window that holds more than a page is read whole, whichever end Binance answers from`() {
    for (newestFirst in listOf(true, false)) {
      var reads = 0
      val read: suspend (Long, Long) -> List<Dated<Long>> = { from, to ->
        reads++
        val within = rows.filter { it.time in from..to }
        if (newestFirst) within.takeLast(10) else within.take(10)
      }

      val all = runBlocking { rowsBetween(0, 1000, limit = 10, read = read) }

      assertThat(all.map { it.row }.sorted()).isEqualTo((1L..25L).toList())
      assertThat(reads > 1).isEqualTo(true)
    }
  }

  @Test
  fun `a window short of a page is one read`() {
    var reads = 0
    val all = runBlocking {
      rowsBetween(0, 1000, limit = 100) { _, _ ->
        reads++
        rows
      }
    }
    assertThat(all.size).isEqualTo(25)
    assertThat(reads).isEqualTo(1)
  }

  @Test
  fun `more than a page in one instant cannot be listed, and is not passed over`() {
    val sameInstant = (1L..10L).map { Dated(it, time = 50, id = it.toString()) }
    assertThat(codeOf { rowsBetween(50, 50, limit = 10) { _, _ -> sameInstant } })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `windows are walked back from the newest to the oldest, a week at a time`() {
    val week = 7.days.inWholeMilliseconds
    val newest = 100 * week
    val windows = mutableListOf<Pair<Long, Long>>()
    // Only the third week back has any rows.
    val window: suspend (Long, Long) -> List<String> = { from, to ->
      windows += from to to
      if (newest - 2 * week - 5 in from..to) listOf("found") else emptyList()
    }

    val first = runBlocking {
      pageOfWindows(cursors, "scope", null, newest, oldest = newest - 4 * week, window)
    }

    // One call skips the empty weeks, and the page holds the first week that has rows.
    assertThat(first.items).containsExactly("found")
    assertThat(windows)
        .containsExactly(
            newest - week + 1 to newest,
            newest - 2 * week + 1 to newest - week,
            newest - 3 * week + 1 to newest - 2 * week)
    assertThat(first.nextCursor).isNotNull()

    windows.clear()
    val rest = runBlocking {
      pageOfWindows(cursors, "scope", first.nextCursor, newest, oldest = newest - 4 * week, window)
    }
    assertThat(rest.items).isEmpty()
    assertThat(rest.nextCursor).isNull()
    // The last window ends at the oldest time in the listing, and nothing older is read.
    assertThat(windows.last()).isEqualTo(newest - 4 * week to newest - 4 * week)
  }

  @Test
  fun `a cursor is taken back only by the listing it is of`() {
    val week = 7.days.inWholeMilliseconds
    val page = runBlocking {
      pageOfWindows(cursors, "one", null, 10 * week, oldest = 0) { _, _ -> listOf(1) }
    }
    assertThat(
            codeOf {
              pageOfWindows(cursors, "another", page.nextCursor, 10 * week, 0) { _, _ -> listOf(1) }
            })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { pageOfWindows(cursors, "one", "nonsense", 0, 0) { _, _ -> listOf(1) } })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `pages are stepped back by time, and rows that share the time of a page's end come once`() {
    // Rows 10 to 14 have the same time, and the first page ends among them.
    val listing =
        (1L..25L).map { number -> number to if (number in 10L..14L) 100L else number * 10 }
    val read: suspend (Long?) -> List<Pair<Long, Long>> = { to ->
      listing.filter { to == null || it.second <= to }.takeLast(13)
    }
    val seen = mutableListOf<Long>()
    var cursor: String? = null
    var pages = 0
    do {
      val (page, next) =
          runBlocking {
            pageBack(
                cursors,
                "scope",
                cursor,
                newest = null,
                limit = 13,
                { it.first },
                { it.second },
                read)
          }
      seen += page.map { it.first }
      cursor = next
      pages++
    } while (cursor != null)

    assertThat(seen).isEqualTo((25L downTo 1L).toList())
    assertThat(pages).isEqualTo(3)
  }
}
