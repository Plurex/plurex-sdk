package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.Asset
import io.plurex.sdk.assets.MarketKind

/** A name that a provider uses. */
internal data class Named(val provider: String, val name: String) : Comparable<Named> {
  override fun compareTo(other: Named): Int =
      compareValuesBy(this, other, { it.name }, { it.provider })

  /** The names of an asset that has only this one. */
  fun alone(): Map<String, List<String>> = mapOf(provider to listOf(name))

  override fun toString(): String = "$name on $provider"
}

/** Every name the catalogue has for the asset, sorted by provider. */
internal fun Asset.named(): List<Named> =
    names.toSortedMap().flatMap { (provider, names) -> names.map { Named(provider, it) } }

/**
 * The catalogue and the names left as they are, while a run changes them. A run only adds to them:
 * an asset, a provider's name for an asset, or a name left as it is.
 */
internal class Draft(assets: Collection<Asset>, left: Collection<LeftAsIs>) {
  private val assets = assets.associateByTo(sortedMapOf()) { it.id }
  private val left = left.associateTo(sortedMapOf()) { Named(it.provider, it.name) to it.reason }
  private val mapped =
      assets.flatMap { asset -> asset.named().map { it to asset.id } }.toMap(mutableMapOf())
  private val byName =
      assets
          .flatMap { asset -> asset.names.values.flatten().map { it to asset.id } }
          .groupByTo(mutableMapOf(), { it.first }, { it.second })

  fun assets(): List<Asset> = assets.values.toList()

  fun left(): List<LeftAsIs> =
      left.map { (named, reason) -> LeftAsIs(named.provider, named.name, reason) }

  fun asset(id: String): Asset? = assets[id]

  /** The asset the catalogue lists [named] under, or null. */
  fun mapped(named: Named): Asset? = mapped[named]?.let(assets::getValue)

  /** Why [named] is left as it is, or null if it is not. */
  fun reasonLeft(named: Named): String? = left[named]

  /** Whether [named] has a verdict: it is mapped, or it is left as it is. */
  fun isSettled(named: Named): Boolean = named in mapped || named in left

  /** Whether [name] is an identifier, or a name some provider uses for an asset. */
  fun isKnown(name: String): Boolean = name in assets || name in byName

  /**
   * The assets that [name] could mean. The asset with [name] as its identifier comes first. After
   * it come the assets that some provider calls [name], sorted by identifier.
   */
  fun found(name: String): List<Asset> =
      (listOfNotNull(assets[name]) + byName[name].orEmpty().sorted().map(assets::getValue))
          .distinct()

  fun add(asset: Asset) {
    check(asset.id !in assets) { "${asset.id} is already an asset" }
    assets[asset.id] = asset.copy(names = emptyMap())
    asset.named().forEach { addName(asset.id, it) }
  }

  /**
   * Records [named] as a name its provider uses for the asset [id], after any names the provider
   * already has for it. Adding the same name again changes nothing.
   */
  fun addName(id: String, named: Named) {
    val asset = assets.getValue(id)
    if (mapped[named] == id) return
    check(!isSettled(named)) { "$named is already settled" }
    val names = asset.names[named.provider].orEmpty() + named.name
    assets[id] = asset.copy(names = asset.names + (named.provider to names))
    mapped[named] = id
    byName.getOrPut(named.name) { mutableListOf() } += id
  }

  /**
   * Records that [provider] uses [name] for the asset [id] in markets of [kind]. If that kind
   * already had another name, [name] replaces it there. The other name remains one of the asset's
   * names.
   */
  fun nameIn(id: String, provider: String, kind: MarketKind, name: String) {
    val asset = assets.getValue(id)
    check(name in asset.names[provider].orEmpty()) { "$name is no name of $id on $provider" }
    val byKind = asset.byKind[provider].orEmpty() + (kind to name)
    assets[id] = asset.copy(byKind = asset.byKind + (provider to byKind))
  }

  /** Leaves [named] as it is, for [reason]. A name that was already left keeps its first reason. */
  fun leave(named: Named, reason: String) {
    check(named !in mapped) { "$named is mapped" }
    left.putIfAbsent(named, reason)
  }
}
