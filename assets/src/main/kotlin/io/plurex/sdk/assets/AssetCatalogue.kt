package io.plurex.sdk.assets

/**
 * The asset catalogue: one identifier for an asset on every exchange, with each exchange's names
 * for it. It says which asset a provider's name is, and what a provider calls an asset. [assets]
 * are in order of identifier, and [ranking] is the order market lists put assets in. Assets that
 * break a rule of the catalogue are refused.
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

  /** For each provider, the asset of each name the catalogue records for it. */
  private val named: Map<String, Map<String, Asset>> =
      this.assets
          .flatMap { asset ->
            asset.names.flatMap { (provider, names) -> names.map { Triple(provider, it, asset) } }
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
   * The asset [provider] calls [name], or null where the catalogue records none. A name is an asset
   * only where it has been confirmed for that provider, whatever another provider means by it and
   * even where it is the identifier of an asset: a share one exchange lists under a coin's ticker
   * is not the coin.
   */
  fun assetOf(provider: String, name: String): Asset? = named[provider]?.get(name)

  /**
   * Every name [provider] uses for the asset [identifier] or has used. Null where there is no such
   * asset, or the provider is not confirmed on it.
   */
  fun namesOn(provider: String, identifier: String): List<String>? =
      byId[identifier]?.names?.get(provider)

  /**
   * The name [provider] uses for the asset [identifier] in a market of [kind]. The name in
   * [MarketKind.SPOT] is the name of the asset itself, as in a balance. Null where there is no such
   * asset, the provider is not confirmed on it, or the provider has more than one name for it and
   * was never seen to list it in that kind.
   */
  fun nameOn(provider: String, identifier: String, kind: MarketKind): String? {
    val asset = byId[identifier] ?: return null
    val names = asset.names[provider] ?: return null
    return names.singleOrNull() ?: asset.byKind[provider]?.get(kind)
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
