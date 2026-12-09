package io.plurex.sdk.assets.refresh

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A provider's name that is deliberately not in the catalogue, and why. */
@Serializable data class LeftAsIs(val provider: String, val name: String, val reason: String)

/** The names a left-as-is file holds. A file with nothing in it holds none. */
fun leftAsIsFromJson(json: String): List<LeftAsIs> =
    if (json.isBlank()) emptyList() else Json.decodeFromString<List<LeftAsIs>>(json)

/** The left-as-is file of [left]: one name a line, in order of provider and then of name. */
fun leftAsIsToJson(left: Collection<LeftAsIs>): String {
  val lines =
      left.sortedWith(compareBy({ it.provider }, { it.name })).map { Json.encodeToString(it) }
  return if (lines.isEmpty()) "[]\n" else lines.joinToString(",\n", "[\n", "\n]\n") { "  $it" }
}
