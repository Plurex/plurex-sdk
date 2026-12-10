package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.Asset

/** A name as a provider uses it. */
internal data class Named(val provider: String, val name: String) : Comparable<Named> {
  override fun compareTo(other: Named): Int =
      compareValuesBy(this, other, { it.name }, { it.provider })

  /** The name as the names of an asset that has no other. */
  fun alone(): Map<String, List<String>> = mapOf(provider to listOf(name))

  override fun toString(): String = "$name on $provider"
}

/** Every name the catalogue has of the asset, in order of provider. */
internal fun Asset.named(): List<Named> =
    names.toSortedMap().flatMap { (provider, names) -> names.map { Named(provider, it) } }

/**
 * The catalogue and the names left as they are, as a run changes them. It only ever gains: an
 * asset, a provider's name of an asset, or a name left as it is.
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

  /** Why [named] is left as it is, or null where it is not. */
  fun reasonLeft(named: Named): String? = left[named]

  /** Whether [named] has a verdict: it is mapped, or it is left as it is. */
  fun isSettled(named: Named): Boolean = named in mapped || named in left

  /** Whether [name] is an identifier, or a name some provider uses for an asset. */
  fun isKnown(name: String): Boolean = name in assets || name in byName

  /**
   * The assets [name] could be: the one it is the identifier of, and then every asset some provider
   * uses it as the name of, in order of identifier.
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
   * Records [named] as a name its provider uses of the asset [id], after any it already has. Saying
   * it twice changes nothing.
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

  /** Raises the decimals of the asset [id] to [decimals]. They are never lowered. */
  fun raiseDecimals(id: String, decimals: Int) {
    val asset = assets.getValue(id)
    if (decimals > (asset.decimals ?: -1)) assets[id] = asset.copy(decimals = decimals)
  }

  /** Leaves [named] as it is for [reason]. A name already left keeps the reason it has. */
  fun leave(named: Named, reason: String) {
    check(named !in mapped) { "$named is mapped" }
    left.putIfAbsent(named, reason)
  }
}
