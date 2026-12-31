package io.plurex.sdk.provider.valr.host

import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.toCursorCount
import io.plurex.sdk.execution.toCursorMillis
import kotlin.time.Instant

/**
 * Pages through one of VALR's histories by time, newest first. A page is requested up to the time
 * of the last record seen, and skips the records of that time that were already read. VALR can also
 * list what comes before a record's ID. That is not used, because the IDs of its older records are
 * not in time order, so some records would be missed and others returned twice.
 */
internal class ValrNewestFirst(listing: String) {
  private val cursors = ListingCursors(listing, 2)

  /**
   * Where a page starts: at [endTime], or at the newest record if it is null, after skipping [skip]
   * records.
   */
  data class Start(val endTime: Instant?, val skip: Int)

  /**
   * Decodes a cursor. Only a cursor of this listing is accepted, so nothing else is sent to VALR.
   */
  fun start(cursor: String?): Start {
    if (cursor == null) return Start(null, 0)
    val (endTime, skip) = cursors.decode(cursor)
    return Start(Instant.fromEpochMilliseconds(endTime.toCursorMillis()), skip.toCursorCount())
  }

  /** The cursor after a full page that began at [start]. [times] are the times of its records. */
  fun next(start: Start, times: List<Instant>): String {
    val last = times.last()
    val read = times.count { it == last } + if (last == start.endTime) start.skip else 0
    return cursors.encode(last.toEpochMilliseconds().toString(), read.toString())
  }
}
