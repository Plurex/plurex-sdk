package io.plurex.sdk.assets.refresh

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A refresh at which [name], which [provider] uses and no asset is found by, had the price and the
 * day's change of the asset [asset]. [observedAt] is when the provider was observed at the first
 * refresh that saw it so. One refresh is not enough to say a name is another name of an asset: two
 * coins can share a price for a moment. A name is put to review only when a later refresh sees the
 * same.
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
