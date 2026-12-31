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
 * Code shared by the listings of an account's history. Bybit serves history in windows of a few
 * days, so a listing reads windows backwards from now through what Bybit retains. Its cursor holds
 * the position it has reached.
 */

/** The most windows that one page reads before it is returned empty, with a cursor. */
internal const val MAX_WINDOWS_PER_PAGE = 8

/** The longest period of history that Bybit serves in one request. */
internal val HISTORY_WINDOW = 7.days

/** How far back Bybit keeps history. */
internal val HISTORY_RETENTION = 728.days

private const val RATE_LIMIT_RETRIES = 3
private val RATE_LIMIT_WAIT = 1.seconds

/**
 * Reads one page of history backwards from [start]. [window] reads the window at a cursor. It
 * returns the items of that window and the cursor of the next older one, or null if there is
 * nothing older. Empty windows are skipped, up to [MAX_WINDOWS_PER_PAGE] of them. After a long gap
 * in the history a page can therefore be empty and still have a cursor, which means that the
 * listing has not ended.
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
 * Retries when a rate limit is hit. Bybit's limits reset each second, and reading many windows can
 * reach them. If Bybit asks for a longer wait, for example because it has blocked the address, the
 * error is thrown at once.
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

/** Encodes the position in a listing as the cursor that is returned to the caller. */
internal inline fun <reified CURSOR> CURSOR.encodeCursor(): String =
    Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(Json.encodeToString(this).toByteArray(Charsets.UTF_8))

/** Decodes a cursor. One that no listing issued is refused with [ErrorCodes.INVALID_REQUEST]. */
internal inline fun <reified CURSOR> String.decodeCursor(): CURSOR =
    try {
      Json.decodeFromString(String(Base64.getUrlDecoder().decode(this), Charsets.UTF_8))
    } catch (e: SerializationException) {
      throw notACursor(e)
    } catch (e: IllegalArgumentException) {
      throw notACursor(e)
    }
