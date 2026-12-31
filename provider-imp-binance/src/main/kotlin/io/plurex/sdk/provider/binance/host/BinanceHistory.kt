package io.plurex.sdk.provider.binance.host

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.notACursor
import io.plurex.sdk.execution.toCursorMillis
import io.plurex.sdk.provider.binance.client.binanceError
import kotlin.time.Duration.Companion.days

/*
 * Pages through an account's history newest first, although Binance lists it by time.
 *
 * If a spot request has only an end time, Binance returns the newest rows before that time, so spot
 * listings step back one page at a time. A futures API returns only the rows within a time window.
 * Its documentation does not say that it returns the newest rows when a window holds more than a
 * page. Futures listings therefore step back one window at a time, and read each window in full.
 */

/**
 * The longest time range that a futures API accepts in one request for orders, trades or income.
 */
internal val BINANCE_FUTURES_WINDOW = 7.days

/**
 * How far back a futures listing goes. Binance keeps an account's trades for three months, and
 * drops an order ninety days after it was created.
 */
internal val BINANCE_FUTURES_RETENTION = 90.days

/** One row of a history, with its time and an ID that is unique within its listing. */
internal class Dated<R>(val row: R, val time: Long, val id: String)

/**
 * Returns every row from [from] to [to], inclusive, from a listing that returns at most [limit]
 * rows per request. A full page means that the window may hold more rows, either before or after
 * those returned. The function then reads the window again on each side of them, until every
 * response is shorter than a page.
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
 * Returns one page, newest first, of a listing that is read one window at a time. The page holds
 * the rows that [window] returns for the newest unread window that has any, and a cursor to the
 * window before it. The listing ends at [oldest].
 *
 * A cursor holds the start of its page, the end of the listing and the listing's [scope]. A cursor
 * from another listing is rejected.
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
 * The position in a listing that steps back one page at a time. It covers the rows at or before the
 * time [at] whose number is less than [below].
 */
internal class PageBack(val at: Long?, val below: Long)

/**
 * Returns one page, newest first, of a listing that is read one page at a time. The API must return
 * the newest [limit] rows at or before a given time.
 *
 * Row numbers increase as rows are created. The next page is therefore requested from the time of
 * the oldest row of this page, and keeps only rows with lower numbers. Rows that share that time
 * are neither missed nor listed twice.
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
