package io.plurex.sdk.assets

/**
 * The asset catalogue: one identifier for an asset on every exchange, with what is known of it.
 * [assets] are in order of identifier, and [ranking] is the order market lists put assets in.
 * Assets that break a rule of the catalogue are refused.
 */
class AssetCatalogue(assets: Collection<Asset>, val ranking: List<String>) {
  val assets: List<Asset> = assets.sortedBy { it.id }

  init {
    val problems = catalogueProblems(this.assets, ranking)
    require(problems.isEmpty()) { "The catalogue breaks its rules: ${problems.joinToString("; ")}" }
  }

  private val byId: Map<String, Asset> = this.assets.associateBy { it.id }

  /** For each name any provider uses, the assets it is used for. */
  private val byName: Map<String, List<Asset>> =
      this.assets
          .flatMap { asset -> asset.names.values.flatten().distinct().map { it to asset } }
          .groupBy({ it.first }, { it.second })

  /** For each provider, the identifier of each name the catalogue records for it. */
  private val identifiers: Map<String, Map<String, String>> =
      this.assets
          .flatMap { asset ->
            asset.names.flatMap { (provider, names) ->
              names.map { Triple(provider, it, asset.id) }
            }
          }
          .groupBy { it.first }
          .mapValues { (_, named) -> named.associate { it.second to it.third } }

  /** The asset whose identifier is [identifier], or null. */
  fun byIdentifier(identifier: String): Asset? = byId[identifier]

  /**
   * The assets found by [identifierOrName]: the asset it is the identifier of, and then every asset
   * some provider uses it as the name of, in order of identifier. Two providers can use one name
   * for different assets, so there can be more than one.
   */
  fun find(identifierOrName: String): List<Asset> =
      (listOfNotNull(byId[identifierOrName]) + byName[identifierOrName].orEmpty()).distinct()

  /**
   * The identifier of the asset [provider] calls [name]. A name the catalogue does not record for
   * that provider is returned as it is, whatever another provider means by it. Null where such a
   * name is the identifier of an asset: the provider is not confirmed to mean that asset by it, so
   * a market under the name is not offered.
   */
  fun identifierOf(provider: String, name: String): String? =
      identifiers[provider]?.get(name) ?: name.takeIf { it !in byId }

  /**
   * The name [provider] uses for the asset [identifier] itself: the first of its names. An
   * identifier that is no asset of the catalogue is returned as it is. Null where it is an asset
   * the provider is not confirmed on.
   */
  fun nameOn(provider: String, identifier: String): String? = namesOn(provider, identifier)?.first()

  /**
   * Every name [provider] uses for the asset [identifier], the name of the asset itself first. An
   * identifier that is no asset of the catalogue is the one name. Null where it is an asset the
   * provider is not confirmed on.
   */
  fun namesOn(provider: String, identifier: String): List<String>? {
    val asset = byId[identifier] ?: return listOf(identifier)
    return asset.names[provider]
  }

  companion object {
    private const val RESOURCES = "/io/plurex/sdk/assets"

    /** The catalogue this jar holds. */
    fun load(): AssetCatalogue = of(resource("catalogue.json"), resource("ranking.json"))

    /** The catalogue of a catalogue file's text and a ranking file's text. */
    fun of(catalogueJson: String, rankingJson: String): AssetCatalogue =
        AssetCatalogue(assetsFromJson(catalogueJson), rankingFromJson(rankingJson))

    private fun resource(name: String): String =
        checkNotNull(AssetCatalogue::class.java.getResourceAsStream("$RESOURCES/$name")) {
              "The jar has no $RESOURCES/$name"
            }
            .use { it.readBytes().decodeToString() }
  }
}
