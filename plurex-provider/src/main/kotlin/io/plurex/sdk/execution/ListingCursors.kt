package io.plurex.sdk.execution

import java.util.Base64

/**
 * The cursors of one listing of a host that pages its exchange itself. A cursor is the listing's
 * own name and what its next page is asked for by, encoded, so that only what the listing gave out
 * reads back as a cursor of it. A string from anywhere else, another listing's cursor among them,
 * is refused as a cursor that was not issued, before the exchange is asked anything.
 *
 * A cursor holds [size] values, each of one line and none of them empty.
 */
class ListingCursors(private val listing: String, private val size: Int) {

  fun encode(vararg values: String): String {
    require(values.size == size) { "A cursor of $listing holds $size values" }
    // What the exchange gave to ask the next page by, such as a record's ID, is nothing to ask by.
    if (values.any { it.isEmpty() || DELIMITER in it })
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.UPSTREAM_FAILURE, "The host gave nothing to page $listing by"))
    return ENCODER.encodeToString(
        (listOf(listing) + values).joinToString(DELIMITER).toByteArray(Charsets.UTF_8))
  }

  /**
   * The values of [cursor]. Throws with `INVALID_REQUEST` when this listing did not give it out.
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

/** A cursor's value as a count of what was read, which is never negative. */
fun String.toCursorCount(): Int = toIntOrNull()?.takeIf { it >= 0 } ?: throw notACursor()

/** A cursor's value as a time, in milliseconds. */
fun String.toCursorMillis(): Long = toLongOrNull() ?: throw notACursor()

/**
 * Holds a listing that is one page to having been asked with no cursor: it gives none out, so any
 * cursor is one it did not give, and is refused before the exchange is called.
 */
fun requireNoCursor(cursor: String?) {
  if (cursor != null) throw notACursor()
}
