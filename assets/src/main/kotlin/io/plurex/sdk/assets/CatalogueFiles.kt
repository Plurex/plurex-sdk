package io.plurex.sdk.assets

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * An asset as the catalogue's file holds it. [on] is every provider the asset is confirmed on, in
 * order, and [names] is the names of each of them that does not use the identifier alone.
 */
@Serializable
private data class AssetRecord(
    val id: String,
    val category: AssetCategory,
    val stableFor: String? = null,
    val decimals: Int? = null,
    val on: List<String> = emptyList(),
    val names: Map<String, List<String>>? = null,
) {
  fun toAsset(): Asset {
    val others = names.orEmpty()
    require(on == on.distinct().sorted()) { "$id is on providers that are not in order, once each" }
    require(names == null || others.isNotEmpty()) { "$id has names with nothing in them" }
    require(on.containsAll(others.keys)) { "$id has a name on a provider it is not on" }
    require(listOf(id) !in others.values) { "$id has its identifier written as a provider's name" }
    return Asset(id, category, stableFor, decimals, on.associateWith { others[it] ?: listOf(id) })
  }
}

/** A field with no value is left out, and a list with nothing in it is written. */
private val FILE_JSON = Json {
  explicitNulls = false
  encodeDefaults = true
}

/** The assets a catalogue file holds. A file with nothing in it holds none. */
fun assetsFromJson(json: String): List<Asset> =
    if (json.isBlank()) emptyList()
    else FILE_JSON.decodeFromString<List<AssetRecord>>(json).map { it.toAsset() }

/**
 * The catalogue file of [assets]: one asset a line, in order of identifier, with the providers it
 * is on in order, and a provider's names only where they are not the identifier alone. The same
 * assets always give the same file, so a change to the catalogue is a change to the lines of the
 * assets it touched.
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
                      on = asset.names.keys.sorted(),
                      names =
                          asset.names
                              .filterValues { it != listOf(asset.id) }
                              .toSortedMap()
                              .takeIf { it.isNotEmpty() },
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
