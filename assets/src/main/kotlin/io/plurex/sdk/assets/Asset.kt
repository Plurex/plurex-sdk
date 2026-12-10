package io.plurex.sdk.assets

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What an asset is. */
enum class AssetCategory {
  /** A currency a state issues. Its identifier is its ISO 4217 code. */
  FIAT,
  CRYPTO,
  /** A crypto asset held to the value of another asset. */
  STABLECOIN,
}

/** The kinds of market an exchange can name an asset in. */
@Serializable
enum class MarketKind {
  /** A market in the asset itself. Its name here is the name of a balance of it. */
  @SerialName("spot") SPOT,
  @SerialName("perpetual") PERPETUAL,
  @SerialName("future") FUTURE,
  @SerialName("option") OPTION,
}

/** One asset of the catalogue. */
data class Asset(
    /** The one name of the asset on every exchange. It never changes. */
    val id: String,
    val category: AssetCategory,
    /**
     * The identifier of the asset a stablecoin is held to the value of. Null for any other asset.
     */
    val stableFor: String? = null,
    /**
     * For each provider the asset is confirmed on, by the provider's ID, every name that provider
     * uses for it or has used. It is most often the identifier alone. Their order says nothing.
     */
    val names: Map<String, List<String>> = emptyMap(),
    /**
     * For each provider that has more than one name for the asset, the name it uses in each kind of
     * market, as an exchange names a coin one way on spot and another on its perpetual. A kind the
     * provider was never seen to list the asset in is not here. A provider with one name is not
     * here: it uses that name in every kind.
     */
    val byKind: Map<String, Map<MarketKind, String>> = emptyMap(),
)

/** What an identifier is: a ticker, or a ticker, a dot and a qualifier, of 1 to 32 characters. */
val IDENTIFIER: Regex = Regex("""^[A-Z0-9]+(\.[A-Z0-9]+)?$""")

const val IDENTIFIER_MAX_LENGTH: Int = 32

/** Whether [id] can be the identifier of an asset. */
fun isIdentifier(id: String): Boolean =
    id.length in 1..IDENTIFIER_MAX_LENGTH && IDENTIFIER.matches(id)
