package io.plurex.sdk.execution

import java.util.Base64

/**
 * Encodes and decodes the cursors of one listing, for a host that pages through its exchange's
 * results itself. A cursor holds the listing's name and what is needed to ask for the next page.
 * Any string this listing did not issue, including another listing's cursor, is refused before the
 * exchange is called.
 *
 * A cursor holds [size] values. Each value is a single line, and none is empty.
 */
class ListingCursors(private val listing: String, private val size: Int) {

  fun encode(vararg values: String): String {
    require(values.size == size) { "A cursor of $listing holds $size values" }
    // The exchange gave an unusable value, such as an empty record ID, to ask for the next page
    // with.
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
    // Each cursor has exactly one valid spelling. If the values do not encode back to the same
    // string, this listing did not issue it.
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
 * For a listing that always has exactly one page. It never issues a cursor, so any cursor is
 * refused before the exchange is called.
 */
fun requireNoCursor(cursor: String?) {
  if (cursor != null) throw notACursor()
}
