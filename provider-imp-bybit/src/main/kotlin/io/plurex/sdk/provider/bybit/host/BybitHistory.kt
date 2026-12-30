package io.plurex.sdk.provider.bybit.host

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.notACursor
import java.util.Base64
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/*
 * What the listings of an account's history share. Bybit serves history a window of days at a
 * time, so a listing walks windows back from now through what Bybit retains, and its cursor says
 * where the walk stands.
 */

/** The most windows one page looks through before it is returned empty, with a cursor. */
internal const val MAX_WINDOWS_PER_PAGE = 8

/** The most history Bybit serves in one request. */
internal val HISTORY_WINDOW = 7.days

/** How far back Bybit keeps history. */
internal val HISTORY_RETENTION = 728.days

private const val RATE_LIMIT_RETRIES = 3
private val RATE_LIMIT_WAIT = 1.seconds

/**
 * One page of a walk back through history from [start]. [window] reads the window a cursor stands
 * at, and returns what it holds and the cursor of what is older, null when nothing is. A window
 * that holds nothing is stepped over, up to [MAX_WINDOWS_PER_PAGE] of them: a long gap in the
 * history is a page that is empty and has a cursor, and not the end of the walk.
 */
internal suspend fun <CURSOR, ITEM> walkWindows(
    start: CURSOR,
    encode: (CURSOR) -> String,
    window: suspend (CURSOR) -> Pair<List<ITEM>, CURSOR?>,
): Page<ITEM> {
  var position = start
  repeat(MAX_WINDOWS_PER_PAGE) {
    val (items, next) = window(position)
    if (items.isNotEmpty() || next == null) return Page(items, next?.let(encode))
    position = next
  }
  return Page(emptyList(), encode(position))
}

/**
 * Bybit's limits reset each second and walking windows can reach them, so a hit waits it out. One
 * that Bybit says lasts longer, as when it has stopped answering an address, is thrown at once.
 */
internal suspend fun <RESULT> waitingOutRateLimit(fetch: suspend () -> RESULT): RESULT {
  repeat(RATE_LIMIT_RETRIES) {
    try {
      return fetch()
    } catch (e: ExecutionHostException) {
      if (e.error.code != ErrorCodes.RATE_LIMITED) throw e
      if ((e.error.retryAfter ?: RATE_LIMIT_WAIT) > RATE_LIMIT_WAIT) throw e
      delay(RATE_LIMIT_WAIT)
    }
  }
  return fetch()
}

/** Where a walk stands, as the cursor a listing gives out. */
internal inline fun <reified CURSOR> CURSOR.encodeCursor(): String =
    Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(Json.encodeToString(this).toByteArray(Charsets.UTF_8))

/** The cursor read back, refused with [ErrorCodes.INVALID_REQUEST] when the listing gave none. */
internal inline fun <reified CURSOR> String.decodeCursor(): CURSOR =
    try {
      Json.decodeFromString(String(Base64.getUrlDecoder().decode(this), Charsets.UTF_8))
    } catch (e: SerializationException) {
      throw notACursor(e)
    } catch (e: IllegalArgumentException) {
      throw notACursor(e)
    }
