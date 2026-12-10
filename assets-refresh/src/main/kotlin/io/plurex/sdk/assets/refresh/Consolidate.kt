package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.Asset
import io.plurex.sdk.assets.AssetCategory
import io.plurex.sdk.assets.FIAT_CODES
import io.plurex.sdk.assets.catalogueProblems
import java.math.BigDecimal

/**
 * What a run gives: the catalogue and the names left as they are, as they now stand, and the
 * review.
 */
class Consolidation(
    val assets: List<Asset>,
    val left: List<LeftAsIs>,
    val review: Review,
    /** Every name that has an asset's price and day's change now: see [Sighting]. */
    val sightings: List<Sighting>,
)

/**
 * Consolidates the names [observations] hold into the catalogue of [assets], by the rules of the
 * refresh in their order. [verdicts] are applied first. Nothing is taken out of the catalogue or of
 * [left]. [sightings] are those the last run gave: a name with an asset's price is put to review as
 * a possible other name of it only where a run on an earlier observation saw the same. The same
 * arguments always give the same result.
 */
fun consolidate(
    observations: List<Observation>,
    assets: List<Asset>,
    ranking: List<String>,
    left: List<LeftAsIs>,
    verdicts: List<Verdict> = emptyList(),
    sightings: List<Sighting> = emptyList(),
): Consolidation = Consolidator(observations, assets, left, sightings).run(ranking, verdicts)

/** What the price check says of a name against an asset. */
private enum class PriceCheck {
  AGREES,
  DISAGREES,
  NOTHING_TO_COMPARE,
}

private class Consolidator(
    observations: List<Observation>,
    assets: List<Asset>,
    left: List<LeftAsIs>,
    sightings: List<Sighting>,
) {
  private val sightedBefore = sightings.associateBy { Triple(it.provider, it.name, it.asset) }
  private val sighted = sortedMapOf<Named, List<String>>()
  private val observed =
      observations.map(::observedNames).associateByTo(sortedMapOf()) { it.provider }
  private val draft = Draft(assets, left)
  private val outcomes = sortedMapOf<Named, Outcome>()
  private val items = mutableListOf<ReviewItem>()

  /**
   * Every name some provider's live markets use, which a multiple or a leveraged token can be of.
   */
  private val consideredAnywhere = observed.values.flatMap { it.considered }.toSet()

  /**
   * Every name an exchange itself says is of something that is not crypto, with where it says so.
   */
  private val notCrypto: Map<String, List<Named>> =
      observed.values
          .flatMap { names ->
            names.underlyings
                .filterValues { words -> words.none { it in RefreshSettings.CRYPTO_UNDERLYINGS } }
                .keys
                .map { Named(names.provider, it) }
          }
          .groupBy { it.name }

  fun run(ranking: List<String>, verdicts: List<Verdict>): Consolidation {
    val everyName =
        observed.values.flatMap { names -> names.all.map { Named(names.provider, it) } }.sorted()
    val settledBefore = everyName.filter(draft::isSettled).toSet()

    outcomes += applyVerdicts(verdicts, draft, observed)
    for (named in everyName) {
      if (named in outcomes) continue
      when {
        named in settledBefore -> outcomes[named] = Outcome.SETTLED
        named.name !in observed.getValue(named.provider).considered ->
            outcomes[named] = Outcome.NOT_CONSIDERED
      }
    }
    val failed = recheckSettled()

    // The rules are gone through until a pass decides nothing more, because what one name is
    // given can settle another: an asset made for one provider's name is what the next
    // provider's same name is compared with. The names found by nothing wait for every other
    // rule, so that such a name is compared with every asset there is to compare it with. What
    // is left is asked of as the catalogue stands at the end, so a run on what this one wrote
    // decides nothing and asks the same.
    // A name more providers use is taken before one fewer use, so that it is the one made an asset
    // and the other is asked of as another name of it.
    val undecided = everyName.filter { it !in outcomes }
    val providersUsing = undecided.groupingBy { it.name }.eachCount()
    val pending =
        undecided
            .sortedWith(compareBy({ -providersUsing.getValue(it.name) }, { it }))
            .toMutableList()
    do {
      val decided =
          pending
              .filter { apply(it, decideKnown(it)) }
              .ifEmpty {
                pending.filter { decideKnown(it) == null && apply(it, decideUnknown(it)) }
              }
      pending -= decided.toSet()
    } while (decided.isNotEmpty())
    for (named in pending) {
      when (val decision = decideKnown(named) ?: decideUnknown(named)) {
        is Decision.Ask -> {
          outcomes[named] = Outcome.of(decision.category)
          items += item(named, decision)
        }
        is Decision.Wait -> outcomes[named] = Outcome.WAITING_OTHER_NAME
        is Decision.Done -> error("$named was decided and is still pending")
      }
    }

    val problems = catalogueProblems(draft.assets(), ranking)
    check(problems.isEmpty()) {
      "The run broke the catalogue's rules: ${problems.joinToString("; ")}"
    }

    // Where a provider has more than one name for an asset, each kind of market has the one name
    // the provider is seen to use in it. A kind two of them are used in is left as it was.
    for (asset in draft.assets()) {
      for ((provider, names) in asset.names) {
        if (names.size < 2) continue
        val kinds = observed[provider]?.kinds ?: continue
        names
            .flatMap { name -> kinds[name].orEmpty().map { it to name } }
            .groupBy({ it.first }, { it.second })
            .forEach { (kind, used) ->
              used.singleOrNull()?.let { draft.nameIn(asset.id, provider, kind, it) }
            }
      }
    }
    items.sortWith(compareBy({ it.provider }, { it.name }, { it.category }))
    val summary =
        observed.mapValues { (provider, names) ->
          val ofProvider = outcomes.filterKeys { it.provider == provider }.values
          ProviderSummary(
              observedAt = names.observedAt,
              names = names.all.size,
              considered = names.considered.size,
              outcomes =
                  Outcome.entries
                      .associate { outcome -> outcome.label to ofProvider.count { it == outcome } }
                      .filterValues { it > 0 },
              priceCheckFailed = failed.count { it.provider == provider },
          )
        }
    return Consolidation(
        draft.assets(),
        draft.left(),
        Review(summary, draft.assets().size, draft.left().size, items.toList()),
        sighted.flatMap { (named, assets) -> assets.map { sighting(named, it) } },
    )
  }

  // What is known of prices.

  private fun price(named: Named): ReferencePrice? =
      observed[named.provider]?.prices?.get(named.name)

  private fun observedPrice(named: Named): ObservedPrice? =
      price(named)?.let {
        ObservedPrice(named.provider, named.name, it.market, it.price.toPlainString())
      }

  /** The name's price on every provider that uses the name and has a price for it. */
  private fun pricesOf(name: String): List<ObservedPrice> =
      observed.keys.mapNotNull { observedPrice(Named(it, name)) }

  /** The names the catalogue has of [asset], in order of provider, but those of [except]. */
  private fun namesOf(asset: Asset, except: String? = null): List<Named> =
      asset.named().filter { it.provider != except }

  /** The asset's price on every provider the catalogue names it on. */
  private fun pricesOf(asset: Asset): List<ObservedPrice> =
      namesOf(asset).mapNotNull(::observedPrice)

  /**
   * The prices [a] and [b] are compared by, like with like: see [comparable]. Null where either has
   * no price.
   */
  private fun compared(a: Named, b: Named): Pair<BigDecimal, BigDecimal>? =
      references(a, b)?.let { it.first.price to it.second.price }

  private fun references(a: Named, b: Named): Pair<ReferencePrice, ReferencePrice>? =
      comparable(
          observed[a.provider]?.pricesByKind?.get(a.name),
          observed[b.provider]?.pricesByKind?.get(b.name),
      )

  // What earlier refreshes saw.

  /** The sighting of [named] at the price of [asset]: the one a run before gave, or this run's. */
  private fun sighting(named: Named, asset: String): Sighting =
      sightedBefore[Triple(named.provider, named.name, asset)]
          ?: Sighting(
              named.provider, named.name, asset, observed.getValue(named.provider).observedAt)

  /** Whether a run on an earlier observation of the provider saw [named] at the asset's price. */
  private fun wasSighted(named: Named, asset: String): Boolean =
      sighting(named, asset).observedAt != observed.getValue(named.provider).observedAt

  private fun agree(prices: Pair<BigDecimal, BigDecimal>): Boolean =
      agree(prices.first, prices.second)

  private fun candidate(asset: Asset) = Candidate(asset.id, asset.category.name, pricesOf(asset))

  private fun isKnown(name: String): Boolean = draft.isKnown(name) || name in consideredAnywhere

  // Step 2: the price check is run again on the names the catalogue lists.

  /**
   * The mapped names whose price agrees with fewer than half of the other providers' prices of the
   * same asset. With two providers that is both names, because neither says which one moved.
   */
  private fun recheckSettled(): List<Named> {
    val failed = mutableListOf<Named>()
    for (asset in draft.assets()) {
      for (named in asset.named()) {
        if (price(named) == null) continue
        val others = namesOf(asset, except = named.provider).mapNotNull { compared(named, it) }
        val agreeing = others.count(::agree)
        if (agreeing * 2 >= others.size) continue
        failed += named
        items +=
            ReviewItem(
                provider = named.provider,
                name = named.name,
                category = ReviewCategory.PRICE_CHECK_FAILED.label,
                note =
                    "It is mapped to ${asset.id}, and its price is not that of ${asset.id} on " +
                        "the other providers. Nothing is changed.",
                prices = pricesOf(named.name),
                candidates = listOf(candidate(asset)),
                suggested = null,
            )
      }
    }
    return failed
  }

  // Step 3: the rules, in their order.

  /** Carries out [decision] for [named]. False where it only asks, or there is none. */
  private fun apply(named: Named, decision: Decision?): Boolean {
    if (decision !is Decision.Done) return false
    when (decision) {
      is Decision.Leave -> draft.leave(named, decision.reason)
      is Decision.MapTo -> draft.addName(decision.asset, named)
      is Decision.Make -> draft.add(decision.asset)
    }
    sighted -= named
    outcomes[named] = decision.outcome
    return true
  }

  private fun item(named: Named, ask: Decision.Ask) =
      ReviewItem(
          provider = named.provider,
          name = named.name,
          category = ask.category.label,
          note = ask.note,
          prices = pricesOf(named.name),
          candidates = ask.candidates.map(::candidate),
          suggested = ask.suggested,
      )

  private fun verdict(
      named: Named,
      verdict: String,
      asset: String? = null,
      category: AssetCategory? = null,
      stableFor: String? = null,
      reason: String? = null,
  ) = Verdict(named.provider, named.name, verdict, asset, category?.name, stableFor, reason)

  /**
   * What the rules that need no search of other assets' prices say of the name. Null where the name
   * is found by nothing and none of them takes it, which leaves it to [decideUnknown].
   */
  private fun decideKnown(named: Named): Decision? {
    val name = named.name
    if (!canBeIdentifier(name)) {
      return Decision.Leave("cannot be an identifier", Outcome.LEFT_NOT_IDENTIFIER)
    }
    decideNotCrypto(named)?.let {
      return it
    }
    decideMultiple(named)?.let {
      return it
    }
    if (isLeveraged(name, ::isKnown)) {
      return Decision.Ask(
          ReviewCategory.LEVERAGED_TOKEN,
          "The name reads as a leveraged token.",
          draft.found(name),
          verdict(named, Verdict.LEAVE, reason = "a leveraged token"),
      )
    }
    if (name in FIAT_CODES && name in observed.getValue(named.provider).quotes) {
      return decideFiat(named)
    }
    // A fiat currency's code that the provider quotes nothing in is some other asset's ticker. It
    // is not the currency, which it is the identifier of, but it can be what another provider
    // calls an asset by the same name.
    val found = draft.found(name).filterNot { name in FIAT_CODES && it.id == name }
    return when {
      found.isNotEmpty() -> decideFound(named, found)
      name in FIAT_CODES ->
          Decision.Ask(
              ReviewCategory.COLLISION,
              "$name is a fiat currency's code, which nothing else takes, and " +
                  "${named.provider} quotes no market in it: it is another asset's ticker. The " +
                  "identifier is the ticker, a dot and a qualifier.",
              listOfNotNull(draft.asset(name)),
              verdict(named, Verdict.NEW),
          )
      else -> null
    }
  }

  /**
   * What the exchange itself says the name is of, where that is not crypto: a share, a currency
   * pair, a commodity. The catalogue holds none of those, so the name is left as it is. Null where
   * the exchange says the name is crypto, or says nothing.
   */
  private fun decideNotCrypto(named: Named): Decision? {
    val words = observed.getValue(named.provider).underlyings[named.name].orEmpty()
    val other = (words - RefreshSettings.CRYPTO_UNDERLYINGS).sorted()
    return when {
      other.isEmpty() -> null
      other.size < words.size ->
          Decision.Ask(
              ReviewCategory.UNCONFIRMED,
              "${named.provider} lists it as ${words.sorted().joinToString(" and ")}: as crypto " +
                  "in one market and as what is not in another.",
              draft.found(named.name),
              null,
          )
      else ->
          Decision.Leave(
              "not crypto: ${named.provider} lists it as ${other.joinToString(" and ")}",
              Outcome.LEFT_NOT_CRYPTO,
          )
    }
  }

  /**
   * A name found by nothing that reads as a token of what an exchange says is not crypto, as
   * `TSLAX` does of `TSLA`, at its price. Null where it does not.
   */
  private fun decideTokenOfNotCrypto(named: Named): Decision? {
    val of =
        notCrypto
            .filterKeys { plain ->
              named.name.startsWith(plain) &&
                  named.name.length - plain.length in 1..RefreshSettings.TOKEN_SUFFIX_MAX
            }
            .values
            .flatten()
            .filter { compared(named, it)?.let(::agree) == true }
            .minWithOrNull(compareBy({ -it.name.length }, { it.provider })) ?: return null
    return Decision.Ask(
        ReviewCategory.POSSIBLE_NOT_CRYPTO,
        "No asset has the name. It reads as a token of ${of.name}, which ${of.provider} lists " +
            "as what is not crypto, at ${price(of)?.price?.toPlainString()}, and its price agrees.",
        emptyList(),
        verdict(
            named,
            Verdict.LEAVE,
            reason = "a token of what is not crypto: ${of.name} on ${of.provider}",
        ),
    )
  }

  /** The exclusion rule of a number before or after a known name. Null where it does not fit. */
  private fun decideMultiple(named: Named): Decision? {
    val name = named.name
    fun reason(multiple: Multiple) =
        "a multiple of an asset: ${multiple.factor.toPlainString()} ${multiple.plain}"
    val multiple = multipleOf(name, ::isKnown)
    if (multiple == null) {
      // A number before a name nobody knows is still not taken for an asset by a rule.
      val unknown = numbersBefore(name).firstOrNull() ?: return null
      return Decision.Ask(
          ReviewCategory.MULTIPLE_UNCONFIRMED,
          "The name reads as ${unknown.factor.toPlainString()} of ${unknown.plain}, which is " +
              "not a name any provider uses.",
          emptyList(),
          verdict(named, Verdict.LEAVE, reason = reason(unknown)),
      )
    }
    val own = price(named)
    // The plain name can be a different asset on each provider, and the multiple is of one of
    // them, so the price of any is enough.
    val plain = pricesOf(multiple.plain)
    val confirmed =
        observed.keys
            .mapNotNull { compared(named, Named(it, multiple.plain)) }
            .any { agree(it.first, it.second * multiple.factor) }
    if (confirmed) return Decision.Leave(reason(multiple), Outcome.LEFT_MULTIPLE)
    val evidence =
        when {
          own == null -> "It has no price to confirm that."
          plain.isEmpty() -> "${multiple.plain} has no price to confirm that."
          else ->
              "Its price is not that multiple of ${multiple.plain}, which is " +
                  plain.joinToString { "${it.price} on ${it.provider}" } +
                  "."
        }
    return Decision.Ask(
        ReviewCategory.MULTIPLE_UNCONFIRMED,
        "The name reads as ${multiple.factor.toPlainString()} of ${multiple.plain}. $evidence",
        draft.found(multiple.plain),
        verdict(named, Verdict.LEAVE, reason = reason(multiple)),
    )
  }

  /** A fiat currency's code that the provider quotes a market in: mapped, or made as fiat. */
  private fun decideFiat(named: Named): Decision {
    val asset = draft.asset(named.name)
    return when {
      asset == null ->
          Decision.Make(
              Asset(named.name, AssetCategory.FIAT, names = named.alone()),
              Outcome.NEW_FIAT,
          )
      named.provider in asset.names -> taken(named, listOf(asset))
      else -> Decision.MapTo(asset.id, Outcome.MAPPED_FIAT)
    }
  }

  /**
   * The name is that of assets its provider already has under other names. A rule never gives an
   * asset a second name on a provider: it is asked, as another name of the asset where the price is
   * that of the provider's own name of it, and as a collision where it is not.
   */
  private fun taken(named: Named, taken: List<Asset>): Decision.Ask {
    val same = taken.firstOrNull { hasPriceOfOwnName(named, it) }
    return Decision.Ask(
        if (same != null) ReviewCategory.POSSIBLE_OTHER_NAME else ReviewCategory.COLLISION,
        taken.joinToString(" ") {
          "${it.id} is already on ${named.provider} as " +
              "${it.names.getValue(named.provider).joinToString(" and ")}."
        } +
            (if (same != null) " The price is that of ${same.id} there."
            else " The price is not that of any of them there."),
        taken,
        if (same != null) verdict(named, Verdict.MAP, asset = same.id)
        else verdict(named, Verdict.NEW),
    )
  }

  /** Whether [named]'s price agrees with that of a name its own provider has of [asset]. */
  private fun hasPriceOfOwnName(named: Named, asset: Asset): Boolean =
      asset.names[named.provider].orEmpty().any {
        compared(named, Named(named.provider, it))?.let(::agree) == true
      }

  /** The name is an identifier, or a name some provider uses for an asset: one of [found]. */
  private fun decideFound(named: Named, found: List<Asset>): Decision {
    val free = found.filterNot { named.provider in it.names }
    if (free.isEmpty()) return taken(named, found)
    val only = free.singleOrNull()
    if (only != null && only.category == AssetCategory.STABLECOIN) {
      // A stablecoin's price says nothing, and the catalogue already says what the name is.
      return Decision.MapTo(only.id, Outcome.MAPPED_STABLECOIN)
    }
    val checks = free.associateWith { priceCheck(named, it) }
    val agreeing = checks.filterValues { it == PriceCheck.AGREES }.keys
    return when {
      agreeing.size == 1 -> Decision.MapTo(agreeing.single().id, Outcome.MAPPED_PRICE)
      agreeing.size > 1 ->
          Decision.Ask(
              ReviewCategory.UNCONFIRMED,
              "The price agrees with more than one asset the name could be.",
              free,
              null,
          )
      PriceCheck.DISAGREES in checks.values ->
          Decision.Ask(
              ReviewCategory.COLLISION,
              "The name is that of ${free.joinToString { it.id }}, and the price is not. The " +
                  "identifier of another asset is the ticker, a dot and a qualifier.",
              free,
              verdict(named, Verdict.NEW),
          )
      else ->
          Decision.Ask(
              ReviewCategory.UNCONFIRMED,
              "The name is that of ${free.joinToString { it.id }}, and there is no price to " +
                  "compare: " +
                  (if (price(named) == null) "the name has none on ${named.provider}."
                  else "no other provider has one."),
              free,
              verdict(named, Verdict.MAP, asset = free.first().id),
          )
    }
  }

  /**
   * The name's price against [asset]'s on the other providers the catalogue names it on, all of
   * which it has to agree with. An asset with no price yet, as every asset is before the first run,
   * is compared through the other providers that use the same name and have no verdict for it: the
   * name agrees where it agrees with one of them.
   */
  private fun priceCheck(named: Named, asset: Asset): PriceCheck {
    if (price(named) == null) return PriceCheck.NOTHING_TO_COMPARE
    val others = namesOf(asset, except = named.provider).mapNotNull { compared(named, it) }
    if (others.isNotEmpty()) {
      return if (others.all(::agree)) PriceCheck.AGREES else PriceCheck.DISAGREES
    }
    val peers =
        observed.keys
            .map { Named(it, named.name) }
            .filter { it.provider != named.provider && !draft.isSettled(it) }
            .mapNotNull { compared(named, it) }
    return when {
      peers.isEmpty() -> PriceCheck.NOTHING_TO_COMPARE
      peers.any(::agree) -> PriceCheck.AGREES
      else -> PriceCheck.DISAGREES
    }
  }

  /**
   * The name is found by nothing: a possible token of what is not crypto, a possible stablecoin, a
   * possible other name of an asset, or a new asset.
   */
  private fun decideUnknown(named: Named): Decision {
    decideTokenOfNotCrypto(named)?.let {
      return it
    }
    val own = price(named)?.price
    if (own != null && isNearOne(own)) {
      return Decision.Ask(
          ReviewCategory.POSSIBLE_STABLECOIN,
          "No asset has the name, and its price is near 1. A stablecoin is never made by a rule.",
          emptyList(),
          verdict(
              named,
              Verdict.NEW,
              asset = named.name,
              category = AssetCategory.STABLECOIN,
              stableFor = "USD",
          ),
      )
    }
    if (own != null) {
      // An asset the provider already has a name for is one this could be a second name of only
      // where one name begins with the other, as RAYSOL does with RAY.
      val priced =
          draft
              .assets()
              .filter { asset ->
                asset.names[named.provider].orEmpty().let { own ->
                  own.isEmpty() ||
                      own.any { it.startsWith(named.name) || named.name.startsWith(it) }
                }
              }
              .mapNotNull { asset ->
                namesOf(asset)
                    .mapNotNull { references(named, it) }
                    .filter {
                      within(
                          it.first.price, it.second.price, RefreshSettings.OTHER_NAME_TOLERANCE) &&
                          movedAlike(it.first, it.second)
                    }
                    .minOfOrNull { (it.second.price - it.first.price).abs() }
                    ?.let { asset to it }
              }
              .sortedWith(compareBy({ it.second }, { it.first.id }))
              .map { it.first }
      // One refresh is a moment, and two coins can share a price for one. Only an asset that had
      // the name's price and its day's change at an earlier refresh too is asked of.
      sighted[named] = priced.map { it.id }
      val twice = priced.filter { wasSighted(named, it.id) }
      if (twice.isNotEmpty()) {
        return Decision.Ask(
            ReviewCategory.POSSIBLE_OTHER_NAME,
            "No asset has the name, and ${twice.size} that it could be another name of " +
                "${if (twice.size == 1) "has" else "have"} had its price and its day's change at " +
                "two refreshes. The nearest are shown.",
            twice.take(MOST_CANDIDATES),
            verdict(named, Verdict.MAP, asset = twice.first().id),
        )
      }
      if (priced.isNotEmpty()) return Decision.Wait
    }
    sighted -= named
    return Decision.Make(
        Asset(named.name, AssetCategory.CRYPTO, names = named.alone()),
        Outcome.NEW_CRYPTO,
    )
  }

  private companion object {
    /** The most candidates a possible other name is shown with. */
    const val MOST_CANDIDATES = 3
  }
}

/** What the rules say of one name, as the catalogue stands. */
private sealed interface Decision {
  /** A decision that is carried out, with what it is counted as. */
  sealed interface Done : Decision {
    val outcome: Outcome
  }

  data class Leave(val reason: String, override val outcome: Outcome) : Done

  /** The name is the provider's name of the asset whose identifier is [asset]. */
  data class MapTo(val asset: String, override val outcome: Outcome) : Done

  data class Make(val asset: Asset, override val outcome: Outcome) : Done

  /**
   * The name has the price of an asset it could be another name of, at this refresh only. It is
   * neither made an asset nor asked of until the next refresh says whether it still has.
   */
  data object Wait : Decision

  /** The rules do not decide: the name is put to review. */
  data class Ask(
      val category: ReviewCategory,
      val note: String,
      val candidates: List<Asset>,
      val suggested: Verdict?,
  ) : Decision
}
