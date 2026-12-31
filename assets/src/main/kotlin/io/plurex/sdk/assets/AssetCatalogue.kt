package io.plurex.sdk.assets

/**
 * The asset catalogue. It has one identifier for each asset, the same on every exchange, and each
 * exchange's names for it. Use it to find which asset a provider's name stands for, and what a
 * provider calls an asset. [assets] are in order of identifier, and [ranking] is the order in which
 * market lists show assets. The constructor throws when the assets break a rule of the catalogue.
 */
class AssetCatalogue(assets: Collection<Asset>, val ranking: List<String>) {
  val assets: List<Asset> = assets.sortedBy { it.id }

  init {
    val problems = catalogueProblems(this.assets, ranking)
    require(problems.isEmpty()) { "The catalogue breaks its rules: ${problems.joinToString("; ")}" }
  }

  private val byId: Map<String, Asset> = this.assets.associateBy { it.id }

  /** For each name that any provider uses, the assets that it is used for. */
  private val byName: Map<String, List<Asset>> =
      this.assets
          .flatMap { asset -> asset.names.values.flatten().distinct().map { it to asset } }
          .groupBy({ it.first }, { it.second })

  /** For each provider, the asset that each of its recorded names stands for. */
  private val named: Map<String, Map<String, Asset>> =
      this.assets
          .flatMap { asset ->
            asset.names.flatMap { (provider, names) -> names.map { Triple(provider, it, asset) } }
          }
          .groupBy { it.first }
          .mapValues { (_, named) -> named.associate { it.second to it.third } }

  /** The asset whose identifier is [identifier], or null when there is none. */
  fun byIdentifier(identifier: String): Asset? = byId[identifier]

  /**
   * The assets that [identifierOrName] can stand for. The asset with that identifier comes first.
   * After it comes every asset that some provider uses it as a name for, in order of identifier.
   * Two providers can use one name for different assets, so there can be more than one.
   */
  fun find(identifierOrName: String): List<Asset> =
      (listOfNotNull(byId[identifierOrName]) + byName[identifierOrName].orEmpty()).distinct()

  /**
   * The asset that [provider] calls [name], or null when the catalogue records none. A name counts
   * only when it has been confirmed for that provider. What another provider means by the name does
   * not matter, even when the name is the identifier of an asset. For example, a share that one
   * exchange lists under a coin's ticker is not the coin.
   */
  fun assetOf(provider: String, name: String): Asset? = named[provider]?.get(name)

  /**
   * Every name that [provider] uses or has used for the asset [identifier]. Null when there is no
   * such asset, or when it is not confirmed on that provider.
   */
  fun namesOn(provider: String, identifier: String): List<String>? =
      byId[identifier]?.names?.get(provider)

  /**
   * The name that [provider] uses for the asset [identifier] in a market of [kind]. The name in
   * [MarketKind.SPOT] is the name of the asset itself, as in a balance. Null when there is no such
   * asset, or when it is not confirmed on that provider. Also null when the provider has more than
   * one name for it and was never seen to list it in that kind.
   */
  fun nameOn(provider: String, identifier: String, kind: MarketKind): String? {
    val asset = byId[identifier] ?: return null
    val names = asset.names[provider] ?: return null
    return names.singleOrNull() ?: asset.byKind[provider]?.get(kind)
  }

  companion object {
    private const val RESOURCES = "/io/plurex/sdk/assets"

    /** Loads the catalogue that is in this jar. */
    fun load(): AssetCatalogue = of(resource("catalogue.json"), resource("ranking.json"))

    /** Makes a catalogue from the text of a catalogue file and the text of a ranking file. */
    fun of(catalogueJson: String, rankingJson: String): AssetCatalogue =
        AssetCatalogue(assetsFromJson(catalogueJson), rankingFromJson(rankingJson))

    private fun resource(name: String): String =
        checkNotNull(AssetCatalogue::class.java.getResourceAsStream("$RESOURCES/$name")) {
              "The jar has no $RESOURCES/$name"
            }
            .use { it.readBytes().decodeToString() }
  }
}
