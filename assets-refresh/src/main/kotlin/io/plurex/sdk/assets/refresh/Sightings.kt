package io.plurex.sdk.assets.refresh

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Records that [provider]'s name [name], which matches no asset, had the same price and the same
 * change over the day as the asset [asset]. [observedAt] is when the provider was observed at the
 * first refresh that saw this. One refresh is not enough to say that the name is another name for
 * the asset, because two coins can share a price for a moment. The name is put to review only when
 * a later refresh sees the same match.
 */
@Serializable
data class Sighting(
    val provider: String,
    val name: String,
    val asset: String,
    val observedAt: String,
)

private val SIGHTINGS_JSON = Json { prettyPrint = true }

fun sightingsFromJson(json: String): List<Sighting> =
    if (json.isBlank()) emptyList() else SIGHTINGS_JSON.decodeFromString(json)

fun sightingsToJson(sightings: List<Sighting>): String =
    SIGHTINGS_JSON.encodeToString(sightings) + "\n"
