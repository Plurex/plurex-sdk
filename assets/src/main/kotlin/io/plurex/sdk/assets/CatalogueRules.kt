package io.plurex.sdk.assets

// The catalogue's rules. Each function returns a message for every place where its rule is broken,
// and an empty list when the rule is kept.

/** An identifier belongs to one asset. */
fun sharedIdentifierProblems(assets: Collection<Asset>): List<String> =
    assets
        .groupingBy { it.id }
        .eachCount()
        .filterValues { it > 1 }
        .map { (id, count) -> "$id is the identifier of $count assets" }
        .sorted()

/** A provider's name maps to at most one asset. */
fun sharedProviderNameProblems(assets: Collection<Asset>): List<String> =
    assets
        .flatMap { asset ->
          asset.names.flatMap { (provider, names) ->
            names.distinct().map { (provider to it) to asset.id }
          }
        }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.size > 1 }
        .map { (named, owners) ->
          "${named.second} on ${named.first} is the name of ${owners.sorted()}"
        }
        .sorted()

/** For each provider an asset is on, there is at least one name, and no name is given twice. */
fun providerNamesProblems(assets: Collection<Asset>): List<String> =
    assets
        .sortedBy { it.id }
        .flatMap { asset ->
          asset.names.toSortedMap().mapNotNull { (provider, names) ->
            when {
              names.isEmpty() -> "${asset.id} is on $provider under no name"
              names.size != names.distinct().size -> "${asset.id} has a name twice on $provider"
              else -> null
            }
          }
        }

/**
 * A provider has names by kind of market only when it has more than one name for the asset. Each
 * name by kind must be one of those names.
 */
fun namesByKindProblems(assets: Collection<Asset>): List<String> =
    assets
        .sortedBy { it.id }
        .flatMap { asset ->
          asset.byKind.toSortedMap().flatMap { (provider, byKind) ->
            val names = asset.names[provider].orEmpty()
            listOfNotNull(
                "${asset.id} has names by kind on $provider, which has one name for it or none"
                    .takeIf { names.size < 2 },
                "${asset.id} has names by kind on $provider with no kind"
                    .takeIf { byKind.isEmpty() },
            ) +
                byKind.values
                    .distinct()
                    .sorted()
                    .filterNot { it in names }
                    .map {
                      "${asset.id} is $it in a kind of market on $provider, which is not a name of it"
                    }
          }
        }

/** An identifier is a ticker, or a ticker, a dot and a qualifier, of 1 to 32 characters. */
fun identifierGrammarProblems(assets: Collection<Asset>): List<String> =
    assets.map { it.id }.filterNot(::isIdentifier).sorted().map { "$it cannot be an identifier" }

/**
 * The code of a fiat currency is used only for that currency. The identifier of a fiat asset is
 * such a code, and no other asset has one as its identifier.
 */
fun fiatCodeProblems(assets: Collection<Asset>): List<String> =
    assets
        .sortedBy { it.id }
        .mapNotNull { asset ->
          val fiat = asset.category == AssetCategory.FIAT
          when {
            fiat && asset.id !in FIAT_CODES ->
                "${asset.id} is fiat and is not a fiat currency's code"
            !fiat && asset.id in FIAT_CODES ->
                "${asset.id} is a fiat currency's code and is not fiat"
            else -> null
          }
        }

/** A stablecoin says which asset it follows the value of, and no other asset does. */
fun stableForProblems(assets: Collection<Asset>): List<String> =
    assets
        .sortedBy { it.id }
        .mapNotNull { asset ->
          val stablecoin = asset.category == AssetCategory.STABLECOIN
          when {
            stablecoin && asset.stableFor == null ->
                "${asset.id} is a stablecoin and has no stableFor"
            !stablecoin && asset.stableFor != null ->
                "${asset.id} is not a stablecoin and has a stableFor"
            else -> null
          }
        }

/**
 * Every identifier in the ranking and every `stableFor` is an asset of the catalogue, and no asset
 * is ranked twice.
 */
fun referenceProblems(assets: Collection<Asset>, ranking: List<String>): List<String> {
  val ids = assets.map { it.id }.toSet()
  return ranking.filterNot { it in ids }.map { "$it is ranked and is not an asset" } +
      ranking
          .groupingBy { it }
          .eachCount()
          .filterValues { it > 1 }
          .keys
          .map { "$it is ranked more than once" } +
      assets
          .sortedBy { it.id }
          .mapNotNull { asset ->
            asset.stableFor
                ?.takeIf { it !in ids }
                ?.let { "${asset.id} is stable for $it, which is not an asset" }
          }
}

/** Every place where [assets] and [ranking] break a rule of the catalogue. */
fun catalogueProblems(assets: Collection<Asset>, ranking: List<String>): List<String> =
    sharedIdentifierProblems(assets) +
        sharedProviderNameProblems(assets) +
        providerNamesProblems(assets) +
        namesByKindProblems(assets) +
        identifierGrammarProblems(assets) +
        fiatCodeProblems(assets) +
        stableForProblems(assets) +
        referenceProblems(assets, ranking)
