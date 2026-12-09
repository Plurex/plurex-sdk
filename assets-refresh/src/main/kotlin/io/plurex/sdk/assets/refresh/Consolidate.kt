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
class Consolidation(val assets: List<Asset>, val left: List<LeftAsIs>, val review: Review)

/**
 * Consolidates the names [observations] hold into the catalogue of [assets], by the rules of the
 * refresh in their order. [verdicts] are applied first. Nothing is taken out of the catalogue or of
 * [left]. The same arguments always give the same result.
 */
fun consolidate(
    observations: List<Observation>,
    assets: List<Asset>,
    ranking: List<String>,
    left: List<LeftAsIs>,
    verdicts: List<Verdict> = emptyList(),
): Consolidation = Consolidator(observations, assets, left).run(ranking, verdicts)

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
) {
  private val observed =
      observations.map(::observedNames).associateByTo(sortedMapOf()) { it.provider }
  private val draft = Draft(assets, left)
  private val outcomes = sortedMapOf<Named, Outcome>()
  private val items = mutableListOf<ReviewItem>()

  /**
   * Every name some provider's live markets use, which a multiple or a leveraged token can be of.
   */
  private val consideredAnywhere = observed.values.flatMap { it.considered }.toSet()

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
    val pending = everyName.filter { it !in outcomes }.toMutableList()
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
      val ask = (decideKnown(named) ?: decideUnknown(named)) as Decision.Ask
      outcomes[named] = Outcome.of(ask.category)
      items += item(named, ask)
    }

    val problems = catalogueProblems(draft.assets(), ranking)
    check(problems.isEmpty()) {
      "The run broke the catalogue's rules: ${problems.joinToString("; ")}"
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

  /** The asset's price on every provider the catalogue names it on, but [except]. */
  private fun pricesOf(asset: Asset, except: String? = null): List<ObservedPrice> =
      asset.names
          .filterKeys { it != except }
          .toSortedMap()
          .mapNotNull { (provider, name) -> observedPrice(Named(provider, name)) }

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
      for ((provider, name) in asset.names.toSortedMap()) {
        val named = Named(provider, name)
        val own = price(named) ?: continue
        val others = pricesOf(asset, except = provider)
        val agreeing = others.count { agree(own.price, BigDecimal(it.price)) }
        if (agreeing * 2 >= others.size) continue
        failed += named
        items +=
            ReviewItem(
                provider = provider,
                name = name,
                category = ReviewCategory.PRICE_CHECK_FAILED.label,
                note =
                    "It is mapped to ${asset.id}, and its price is not that of ${asset.id} on " +
                        "the other providers. Nothing is changed.",
                prices = pricesOf(name),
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
    // The plain name's price on the same provider first, and then on the others: two providers
    // can use the plain name for different assets, and the multiple is of one of them.
    val plain = pricesOf(multiple.plain).sortedByDescending { it.provider == named.provider }
    if (own != null && plain.any { agree(own.price, BigDecimal(it.price) * multiple.factor) }) {
      return Decision.Leave(reason(multiple), Outcome.LEFT_MULTIPLE)
    }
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
              Asset(named.name, AssetCategory.FIAT, names = mapOf(named.toPair())),
              Outcome.NEW_FIAT,
          )
      named.provider in asset.names -> taken(named, listOf(asset))
      else -> Decision.MapTo(asset.id, Outcome.MAPPED_FIAT)
    }
  }

  private fun taken(named: Named, taken: List<Asset>) =
      Decision.Ask(
          ReviewCategory.COLLISION,
          taken.joinToString(" ") {
            "${it.id} already has the name ${it.names[named.provider]} on ${named.provider}."
          } + " An asset has one name on a provider.",
          taken,
          verdict(named, Verdict.NEW),
      )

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
    val own = price(named)?.price ?: return PriceCheck.NOTHING_TO_COMPARE
    val others = pricesOf(asset, except = named.provider).map { BigDecimal(it.price) }
    if (others.isNotEmpty()) {
      return if (others.all { agree(own, it) }) PriceCheck.AGREES else PriceCheck.DISAGREES
    }
    val peers =
        observed.keys
            .map { Named(it, named.name) }
            .filter { it.provider != named.provider && !draft.isSettled(it) }
            .mapNotNull { price(it)?.price }
    return when {
      peers.isEmpty() -> PriceCheck.NOTHING_TO_COMPARE
      peers.any { agree(own, it) } -> PriceCheck.AGREES
      else -> PriceCheck.DISAGREES
    }
  }

  /** The name is found by nothing: a possible stablecoin, a possible alias, or a new asset. */
  private fun decideUnknown(named: Named): Decision {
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
      // An asset the provider already has a name for cannot be the asset of another of its names.
      val priced =
          draft
              .assets()
              .filterNot { named.provider in it.names }
              .mapNotNull { asset ->
                pricesOf(asset)
                    .map { BigDecimal(it.price) }
                    .filter { within(own, it, RefreshSettings.ALIAS_TOLERANCE) }
                    .minOfOrNull { (it - own).abs() }
                    ?.let { asset to it }
              }
              .sortedWith(compareBy({ it.second }, { it.first.id }))
              .map { it.first }
      if (priced.isNotEmpty()) {
        return Decision.Ask(
            ReviewCategory.POSSIBLE_ALIAS,
            "No asset has the name, and ${priced.size} that ${named.provider} lists under no " +
                "name ${if (priced.size == 1) "has" else "have"} its price. The nearest are shown.",
            priced.take(MOST_CANDIDATES),
            verdict(named, Verdict.MAP, asset = priced.first().id),
        )
      }
    }
    return Decision.Make(
        Asset(named.name, AssetCategory.CRYPTO, names = mapOf(named.toPair())),
        Outcome.NEW_CRYPTO,
    )
  }

  private companion object {
    /** The most candidates a possible alias is shown with. */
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

  /** The rules do not decide: the name is put to review. */
  data class Ask(
      val category: ReviewCategory,
      val note: String,
      val candidates: List<Asset>,
      val suggested: Verdict?,
  ) : Decision
}
