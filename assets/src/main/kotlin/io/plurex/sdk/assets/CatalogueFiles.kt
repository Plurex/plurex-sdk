package io.plurex.sdk.assets

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** An asset as the catalogue's file holds it. */
@Serializable
private data class AssetRecord(
    val id: String,
    val category: AssetCategory,
    val stableFor: String? = null,
    val decimals: Int? = null,
    val names: Map<String, String> = emptyMap(),
)

/** A field with no value is left out, and a list or an object with nothing in it is written. */
private val FILE_JSON = Json {
  explicitNulls = false
  encodeDefaults = true
}

/** The assets a catalogue file holds. A file with nothing in it holds none. */
fun assetsFromJson(json: String): List<Asset> =
    if (json.isBlank()) emptyList()
    else
        FILE_JSON.decodeFromString<List<AssetRecord>>(json).map {
          Asset(it.id, it.category, it.stableFor, it.decimals, it.names)
        }

/**
 * The catalogue file of [assets]: one asset a line, in order of identifier, with its providers in
 * order. The same assets always give the same file, so a change to the catalogue is a change to the
 * lines of the assets it touched.
 */
fun assetsToJson(assets: Collection<Asset>): String =
    lines(
        assets
            .sortedBy { it.id }
            .map { asset ->
              FILE_JSON.encodeToString(
                  AssetRecord(
                      id = asset.id,
                      category = asset.category,
                      stableFor = asset.stableFor,
                      decimals = asset.decimals,
                      names = asset.names.toSortedMap(),
                  ))
            })

/** The identifiers a ranking file holds, in its order. A file with nothing in it holds none. */
fun rankingFromJson(json: String): List<String> =
    if (json.isBlank()) emptyList() else FILE_JSON.decodeFromString<List<String>>(json)

/** The ranking file of [ranking]: one identifier a line, in the order given. */
fun rankingToJson(ranking: List<String>): String =
    lines(ranking.map { FILE_JSON.encodeToString(it) })

/** A JSON list with one entry a line. */
private fun lines(entries: List<String>): String =
    if (entries.isEmpty()) "[]\n" else entries.joinToString(",\n", "[\n", "\n]\n") { "  $it" }
