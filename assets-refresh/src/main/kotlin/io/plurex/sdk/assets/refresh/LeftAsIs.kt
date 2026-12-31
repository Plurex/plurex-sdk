package io.plurex.sdk.assets.refresh

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A provider's name that is deliberately kept out of the catalogue, and the reason. */
@Serializable data class LeftAsIs(val provider: String, val name: String, val reason: String)

/** Reads the names in a left-as-is file. An empty file gives an empty list. */
fun leftAsIsFromJson(json: String): List<LeftAsIs> =
    if (json.isBlank()) emptyList() else Json.decodeFromString<List<LeftAsIs>>(json)

/**
 * Writes [left] as a left-as-is file: one name on each line, sorted by provider and then by name.
 */
fun leftAsIsToJson(left: Collection<LeftAsIs>): String {
  val lines =
      left.sortedWith(compareBy({ it.provider }, { it.name })).map { Json.encodeToString(it) }
  return if (lines.isEmpty()) "[]\n" else lines.joinToString(",\n", "[\n", "\n]\n") { "  $it" }
}
