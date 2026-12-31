package io.plurex.sdk.assets.refresh

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Why a name is put to review. */
enum class ReviewCategory(val label: String) {
  COLLISION("collision"),
  UNCONFIRMED("unconfirmed"),
  POSSIBLE_OTHER_NAME("possible other name"),
  POSSIBLE_NOT_CRYPTO("possible token of what is not crypto"),
  POSSIBLE_STABLECOIN("possible stablecoin"),
  LEVERAGED_TOKEN("leveraged token"),
  MULTIPLE_UNCONFIRMED("multiple unconfirmed"),
  PRICE_CHECK_FAILED("price check failed"),
}

/** What a run did with a name that a provider uses. Every name has exactly one outcome. */
enum class Outcome(val label: String) {
  SETTLED("settled before the run"),
  VERDICT_MAP("verdict: mapped"),
  VERDICT_NEW("verdict: a new asset"),
  VERDICT_LEAVE("verdict: left as it is"),
  MAPPED_PRICE("mapped: the price agrees"),
  MAPPED_FIAT("mapped: a fiat currency's code"),
  MAPPED_STABLECOIN("mapped: a stablecoin of the catalogue"),
  NEW_CRYPTO("new asset: crypto"),
  NEW_FIAT("new asset: fiat"),
  LEFT_NOT_IDENTIFIER("left as it is: cannot be an identifier"),
  LEFT_MULTIPLE("left as it is: a multiple of an asset"),
  LEFT_NOT_CRYPTO("left as it is: not crypto"),
  REVIEW_COLLISION("review: collision"),
  REVIEW_UNCONFIRMED("review: unconfirmed"),
  REVIEW_POSSIBLE_OTHER_NAME("review: possible other name"),
  REVIEW_POSSIBLE_NOT_CRYPTO("review: possible token of what is not crypto"),
  REVIEW_POSSIBLE_STABLECOIN("review: possible stablecoin"),
  REVIEW_LEVERAGED_TOKEN("review: leveraged token"),
  REVIEW_MULTIPLE_UNCONFIRMED("review: multiple unconfirmed"),
  WAITING_OTHER_NAME("waiting: has an asset's price at this refresh, and the next will tell"),
  NOT_CONSIDERED("not considered: in no market that is trading with a price");

  companion object {
    fun of(category: ReviewCategory): Outcome = valueOf("REVIEW_${category.name}")
  }
}

/** The reference price of [name] on [provider], and the market it was read from. */
@Serializable
data class ObservedPrice(
    val provider: String,
    val name: String,
    val market: String,
    val price: String,
)

/** An asset that a name might be, with its price on each provider that lists it and has a price. */
@Serializable
data class Candidate(val asset: String, val category: String, val prices: List<ObservedPrice>)

/** One name for a person or an agent to decide. */
@Serializable
data class ReviewItem(
    val provider: String,
    val name: String,
    /** The label of a [ReviewCategory]. */
    val category: String,
    /** What the rules found, in words. */
    val note: String,
    /** The name's reference price on every provider that uses the name and has one. */
    val prices: List<ObservedPrice>,
    val candidates: List<Candidate>,
    /**
     * The verdict the rules would give, in the format of `verdicts.json`. Null when the rules have
     * no verdict to suggest. If its asset is null, the reviewer has to choose the identifier.
     */
    val suggested: Verdict?,
)

/** The number of one provider's names, counted by outcome. */
@Serializable
data class ProviderSummary(
    val observedAt: String,
    val names: Int,
    val considered: Int,
    /** By the label of an [Outcome]. The counts add up to [names]. */
    val outcomes: Map<String, Int>,
    /** Settled names whose price check failed. They are counted as settled above. */
    val priceCheckFailed: Int,
)

@Serializable
data class Review(
    /** By provider. */
    val summary: Map<String, ProviderSummary>,
    val assets: Int,
    val leftAsIs: Int,
    val items: List<ReviewItem>,
)

private val REVIEW_JSON = Json {
  prettyPrint = true
  prettyPrintIndent = "  "
  explicitNulls = false
}

fun Review.toJson(): String = REVIEW_JSON.encodeToString(this) + "\n"

/** The review as a page for a person to read: first the counts, then the items of each category. */
fun Review.toMarkdown(): String = buildString {
  val providers = summary.keys.toList()
  fun row(label: String, cell: (ProviderSummary) -> Any) =
      appendLine(
          "| $label | ${providers.joinToString(" | ") { cell(summary.getValue(it)).toString() }} |")

  appendLine("# The review of the asset catalogue's refresh")
  appendLine()
  appendLine("The catalogue has $assets assets, and $leftAsIs names are left as they are.")
  appendLine()
  appendLine("## Summary")
  appendLine()
  appendLine("| | ${providers.joinToString(" | ")} |")
  appendLine("|---|${providers.joinToString("") { "---:|" }}")
  row("observed at") { it.observedAt }
  row("names") { it.names }
  row("names considered") { it.considered }
  for (outcome in Outcome.entries) {
    if (summary.values.any { (it.outcomes[outcome.label] ?: 0) > 0 }) {
      row(outcome.label) { it.outcomes[outcome.label] ?: 0 }
    }
  }
  row("settled names whose price check failed") { it.priceCheckFailed }
  appendLine()
  appendLine("${items.size} items are to be decided.")

  for (category in ReviewCategory.entries) {
    val ofCategory = items.filter { it.category == category.label }
    if (ofCategory.isEmpty()) continue
    appendLine()
    appendLine("## ${category.label.replaceFirstChar { it.uppercase() }} (${ofCategory.size})")
    appendLine()
    appendLine("| Provider | Name | Its price | Candidates | Suggested | Note |")
    appendLine("|---|---|---|---|---|---|")
    for (item in ofCategory) {
      val prices = item.prices.joinToString("<br>") { "${it.provider} ${it.price}" }
      val candidates =
          item.candidates.joinToString("<br>") { candidate ->
            val at = candidate.prices.joinToString(", ") { "${it.provider} ${it.name} ${it.price}" }
            "`${candidate.asset}` ${candidate.category}" + if (at.isEmpty()) "" else ": $at"
          }
      val suggested =
          item.suggested?.let { verdict ->
            listOfNotNull(
                    verdict.verdict,
                    verdict.asset?.let { "`$it`" },
                    verdict.category,
                    verdict.stableFor?.let { "stable for $it" },
                    verdict.reason?.let { "\"$it\"" },
                )
                .joinToString(" ")
          } ?: ""
      appendLine(
          "| ${item.provider} | `${item.name}` | $prices | $candidates | $suggested | ${item.note} |")
    }
  }
}
