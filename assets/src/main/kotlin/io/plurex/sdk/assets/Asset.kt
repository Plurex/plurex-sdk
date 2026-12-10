package io.plurex.sdk.assets

/** What an asset is. */
enum class AssetCategory {
  /** A currency a state issues. Its identifier is its ISO 4217 code. */
  FIAT,
  CRYPTO,
  /** A crypto asset held to the value of another asset. */
  STABLECOIN,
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
     * How many decimals its amounts are accounted in: the most any exchange states for it. Null
     * where no exchange has stated any.
     */
    val decimals: Int? = null,
    /**
     * For each provider the asset is confirmed on, by the provider's ID, the names that provider
     * uses for it. It is most often the identifier alone. Where there is more than one, as when an
     * exchange names a coin one way on spot and another on its perpetual, the first is the name the
     * provider uses of the asset itself, as in a balance.
     */
    val names: Map<String, List<String>> = emptyMap(),
)

/** What an identifier is: a ticker, or a ticker, a dot and a qualifier, of 1 to 32 characters. */
val IDENTIFIER: Regex = Regex("""^[A-Z0-9]+(\.[A-Z0-9]+)?$""")

const val IDENTIFIER_MAX_LENGTH: Int = 32

/** Whether [id] can be the identifier of an asset. */
fun isIdentifier(id: String): Boolean =
    id.length in 1..IDENTIFIER_MAX_LENGTH && IDENTIFIER.matches(id)
