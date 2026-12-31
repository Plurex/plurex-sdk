package io.plurex.sdk.provider.valr.host

import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.toCursorCount
import io.plurex.sdk.execution.toCursorMillis
import kotlin.time.Instant

/**
 * A walk through one of VALR's histories, newest first, by time: a page is what happened up to the
 * time of the last record seen, less the records of that time already read. VALR can also list what
 * comes before a record's ID, but it goes by the order of the IDs, which for its older records is
 * not the order of time: such a walk misses some records and gives others twice.
 */
internal class ValrNewestFirst(listing: String) {
  private val cursors = ListingCursors(listing, 2)

  /** Where a page starts: up to [endTime], null for the newest, after [skip] records of it. */
  data class Start(val endTime: Instant?, val skip: Int)

  /** Read back only from a cursor this listing gave out, so nothing else is sent to VALR. */
  fun start(cursor: String?): Start {
    if (cursor == null) return Start(null, 0)
    val (endTime, skip) = cursors.decode(cursor)
    return Start(Instant.fromEpochMilliseconds(endTime.toCursorMillis()), skip.toCursorCount())
  }

  /** The cursor of the page after a full one that began at [start] and has records of [times]. */
  fun next(start: Start, times: List<Instant>): String {
    val last = times.last()
    val read = times.count { it == last } + if (last == start.endTime) start.skip else 0
    return cursors.encode(last.toEpochMilliseconds().toString(), read.toString())
  }
}
