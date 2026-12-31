package io.plurex.sdk.assets

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The category of an asset. */
enum class AssetCategory {
  /** A currency issued by a state. Its identifier is its ISO 4217 code. */
  FIAT,
  CRYPTO,
  /** A crypto asset whose value is meant to stay equal to that of another asset. */
  STABLECOIN,
}

/** The kinds of market in which an exchange can have its own name for an asset. */
@Serializable
enum class MarketKind {
  /** A spot market. The name used here is also the name used for a balance of the asset. */
  @SerialName("spot") SPOT,
  @SerialName("perpetual") PERPETUAL,
  @SerialName("future") FUTURE,
  @SerialName("option") OPTION,
}

/** One asset of the catalogue. */
data class Asset(
    /** The identifier of the asset, the same on every exchange. It never changes. */
    val id: String,
    val category: AssetCategory,
    /**
     * The identifier of the asset that a stablecoin follows the value of. Null for any other asset.
     */
    val stableFor: String? = null,
    /**
     * Every name that each provider uses or has used for the asset, by the provider's ID. Only the
     * providers that the asset is confirmed on are here. Usually a provider's only name for it is
     * the identifier. The order of the names has no meaning.
     */
    val names: Map<String, List<String>> = emptyMap(),
    /**
     * The name that a provider uses in each kind of market, by the provider's ID. An exchange can
     * use one name for a coin on spot and another on its perpetual. Only providers with more than
     * one name for the asset are here. A provider with one name uses it in every kind. A kind is
     * missing when the provider was never seen to list the asset in it.
     */
    val byKind: Map<String, Map<MarketKind, String>> = emptyMap(),
)

/**
 * The form of an identifier: a ticker, or a ticker, a dot and a qualifier. Its length, 1 to 32
 * characters, is checked separately.
 */
val IDENTIFIER: Regex = Regex("""^[A-Z0-9]+(\.[A-Z0-9]+)?$""")

const val IDENTIFIER_MAX_LENGTH: Int = 32

/** Whether [id] can be the identifier of an asset. */
fun isIdentifier(id: String): Boolean =
    id.length in 1..IDENTIFIER_MAX_LENGTH && IDENTIFIER.matches(id)
