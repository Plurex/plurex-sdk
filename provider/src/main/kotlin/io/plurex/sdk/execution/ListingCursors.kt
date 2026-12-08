package io.plurex.sdk.execution

import java.util.Base64

/**
 * The cursors of one listing, for a host that pages through its exchange's results itself. A cursor
 * encodes the listing's name and what is needed to ask for the next page, so that only a cursor
 * this listing gave out decodes as one of its own. Any other string, including another listing's
 * cursor, is refused as a cursor that was not issued, before the exchange is asked anything.
 *
 * A cursor holds [size] values; each is a single line, and none is empty.
 */
class ListingCursors(private val listing: String, private val size: Int) {

  fun encode(vararg values: String): String {
    require(values.size == size) { "A cursor of $listing holds $size values" }
    // What the exchange gave to ask the next page by, such as a record's ID, is nothing to ask by.
    if (values.any { it.isEmpty() || DELIMITER in it })
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.UPSTREAM_FAILURE,
                "The host's answer gave no way to get the next page of $listing"))
    return ENCODER.encodeToString(
        (listOf(listing) + values).joinToString(DELIMITER).toByteArray(Charsets.UTF_8))
  }

  /**
   * The values held in [cursor]. Throws with `INVALID_REQUEST` when this listing did not issue it.
   */
  fun decode(cursor: String): List<String> {
    val read =
        try {
          String(DECODER.decode(cursor), Charsets.UTF_8).split(DELIMITER)
        } catch (e: IllegalArgumentException) {
          throw notACursor(e)
        }
    if (read.size != size + 1 || read.first() != listing || read.any { it.isEmpty() })
        throw notACursor()
    val values = read.drop(1)
    // A cursor has one spelling: what does not encode back to itself was not given out.
    if (encode(*values.toTypedArray()) != cursor) throw notACursor()
    return values
  }

  private companion object {
    const val DELIMITER = "\n"
    val ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    val DECODER: Base64.Decoder = Base64.getUrlDecoder()
  }
}

/** A cursor value read as a count of what has been read so far, which is never negative. */
fun String.toCursorCount(): Int = toIntOrNull()?.takeIf { it >= 0 } ?: throw notACursor()

/** A cursor's value as a time, in milliseconds. */
fun String.toCursorMillis(): Long = toLongOrNull() ?: throw notACursor()

/**
 * For a listing that is always one page: requires that it was asked for with no cursor. Such a
 * listing never gives out a cursor, so any cursor is refused, before the exchange is called.
 */
fun requireNoCursor(cursor: String?) {
  if (cursor != null) throw notACursor()
}
