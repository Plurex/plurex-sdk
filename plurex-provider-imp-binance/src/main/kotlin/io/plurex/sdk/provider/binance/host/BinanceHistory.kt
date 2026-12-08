package io.plurex.sdk.provider.binance.host

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.notACursor
import io.plurex.sdk.execution.toCursorMillis
import io.plurex.sdk.provider.binance.client.binanceError
import kotlin.time.Duration.Companion.days

/*
 * How an account's history is listed newest first from an exchange that lists it by time. Spot
 * answers a listing bounded only from above with the newest rows under the bound, so its listings
 * step back a page at a time. A futures API answers only within a window of time, and is not said
 * to answer a window that holds more than a page with its newest rows, so its listings step back a
 * window at a time and read each window whole.
 */

/** The longest stretch of time a futures API lists orders, trades or income of in one request. */
internal val BINANCE_FUTURES_WINDOW = 7.days

/**
 * How far back a futures listing is followed: Binance keeps three months of an account's trades,
 * and drops an order ninety days after it was made.
 */
internal val BINANCE_FUTURES_RETENTION = 90.days

/** One row of a history: when it is of, and what tells it from every other row of its listing. */
internal class Dated<R>(val row: R, val time: Long, val id: String)

/**
 * Every row between [from] and [to], both included, of a listing that answers a window with at most
 * [limit] rows. A window that is answered with a full page holds more, on one side of what was
 * answered or the other, so the window is read again on each side of it until every answer is short
 * of a page.
 */
internal suspend fun <R> rowsBetween(
    from: Long,
    to: Long,
    limit: Int,
    read: suspend (from: Long, to: Long) -> List<Dated<R>>,
): List<Dated<R>> {
  val rows = read(from, to)
  if (rows.size < limit) return rows
  val oldest = rows.minOf { it.time }
  val newest = rows.maxOf { it.time }
  if (oldest <= from && newest >= to)
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE,
          "Binance has more than $limit rows between $from and $to, and will not list " +
              "the rest")
  val before = if (oldest > from) rowsBetween(from, oldest, limit, read) else emptyList()
  val after = if (newest < to) rowsBetween(newest, to, limit, read) else emptyList()
  return (before + rows + after).distinctBy { it.id }
}

/**
 * One page of a listing that is read a window at a time, newest first: the rows of the newest
 * window not yet read that holds any, as [window] reads them, and a cursor to the window before it.
 * The listing ends at [oldest]. A cursor says where its page starts, where the listing ends and
 * which listing it is of ([scope]), and is taken back by that listing alone.
 */
internal suspend fun <T> pageOfWindows(
    cursors: ListingCursors,
    scope: String,
    cursor: String?,
    newest: Long,
    oldest: Long,
    window: suspend (from: Long, to: Long) -> List<T>,
): Page<T> {
  var to = newest
  var end = oldest
  if (cursor != null) {
    val (of, at, until) = cursors.decode(cursor)
    if (of != scope) throw notACursor()
    to = at.toCursorMillis()
    end = until.toCursorMillis()
  }
  val span = BINANCE_FUTURES_WINDOW.inWholeMilliseconds
  while (to >= end) {
    val from = maxOf(end, to - span + 1)
    val items = window(from, to)
    val next = (from - 1).takeIf { it >= end }
    if (items.isNotEmpty() || next == null)
        return Page(items, next?.let { cursors.encode(scope, it.toString(), end.toString()) })
    to = next
  }
  return Page(emptyList())
}

/**
 * Where a listing that steps back a page at a time stands: the rows at or before [at], under
 * [below].
 */
internal class PageBack(val at: Long?, val below: Long)

/**
 * One page of a listing that is read a page at a time, newest first, from an API that answers a
 * bound from above with the newest [limit] rows under it. Rows are numbered upwards as they are
 * made, so the next page is asked for from the time of the oldest row of this one, and is the rows
 * numbered under it: rows that share that time are neither left out nor listed twice.
 */
internal suspend fun <R> pageBack(
    cursors: ListingCursors,
    scope: String,
    cursor: String?,
    newest: Long?,
    limit: Int,
    numberOf: (R) -> Long,
    timeOf: (R) -> Long,
    read: suspend (to: Long?) -> List<R>,
): Pair<List<R>, String?> {
  val position =
      if (cursor == null) PageBack(newest, Long.MAX_VALUE)
      else {
        val (of, at, below) = cursors.decode(cursor)
        if (of != scope) throw notACursor()
        PageBack(at.toCursorMillis(), below.toLongOrNull() ?: throw notACursor())
      }
  val rows = read(position.at)
  val reached = rows.filter { numberOf(it) < position.below }.sortedByDescending(numberOf)
  if (rows.size < limit) return reached to null
  val oldest =
      reached.lastOrNull()
          ?: throw binanceError(
              ErrorCodes.UPSTREAM_FAILURE,
              "Binance has more than $limit rows at ${position.at}, and will not list the " +
                  "rest")
  return reached to cursors.encode(scope, timeOf(oldest).toString(), numberOf(oldest).toString())
}
