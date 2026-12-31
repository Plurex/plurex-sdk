package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.Asset
import io.plurex.sdk.assets.AssetCategory
import io.plurex.sdk.assets.FIAT_CODES
import io.plurex.sdk.assets.isIdentifier
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * What a person or an agent decided about one name that a provider uses. [verdict] is one of three:
 *
 * - `map`: the name is a name for the existing asset with the identifier [asset].
 * - `new`: the name is a new asset with the identifier [asset]. Its category is [category], or
 *   crypto if that is null. [stableFor] is given only for a stablecoin.
 * - `leave`: the name is left as it is, for [reason].
 */
@Serializable
data class Verdict(
    val provider: String,
    val name: String,
    val verdict: String,
    val asset: String? = null,
    val category: String? = null,
    val stableFor: String? = null,
    val reason: String? = null,
) {
  companion object {
    const val MAP = "map"
    const val NEW = "new"
    const val LEAVE = "leave"
  }
}

/** Thrown when verdicts cannot be applied. [problems] says what is wrong with each. */
class RefusedVerdicts(val problems: List<String>) :
    IllegalArgumentException(
        "The verdicts are refused, and nothing is written:\n" +
            problems.joinToString("\n") { "  $it" })

private val VERDICTS_JSON = Json { ignoreUnknownKeys = false }

/** Reads the verdicts in a verdicts file. A file that is not a list of verdicts is refused. */
fun verdictsFromJson(json: String): List<Verdict> =
    try {
      if (json.isBlank()) emptyList() else VERDICTS_JSON.decodeFromString<List<Verdict>>(json)
    } catch (e: SerializationException) {
      throw RefusedVerdicts(listOf("the file is not a list of verdicts: ${e.message}"))
    }

/**
 * Applies [verdicts] to [draft]. New assets are made first, so that the same file can map another
 * name to them. A verdict that repeats what the catalogue already has changes nothing, so a file
 * can be applied twice. Returns the names decided, each with its outcome.
 *
 * A verdict is refused in any of these cases:
 *
 * - its provider has no observation, or does not use the name;
 * - it lacks a field that its kind needs, or has a field that its kind does not take;
 * - it would break a rule of the catalogue;
 * - it would change a name that is already settled.
 */
internal fun applyVerdicts(
    verdicts: List<Verdict>,
    draft: Draft,
    observed: Map<String, ObservedNames>,
): Map<Named, Outcome> {
  val problems = mutableListOf<String>()
  val decided = sortedMapOf<Named, Outcome>()
  val order = listOf(Verdict.NEW, Verdict.MAP, Verdict.LEAVE)

  verdicts
      .groupBy { Named(it.provider, it.name) }
      .filterValues { it.size > 1 }
      .keys
      .forEach { problems += "$it has more than one verdict" }

  for (verdict in verdicts.sortedBy { order.indexOf(it.verdict) }) {
    val named = Named(verdict.provider, verdict.name)
    val problem = problemOf(verdict, draft, observed)
    if (problem != null) {
      problems += "$named: $problem"
      continue
    }
    when (verdict.verdict) {
      Verdict.NEW -> {
        val id = verdict.asset!!
        if (draft.asset(id) == null) {
          val category = verdict.category?.let(AssetCategory::valueOf) ?: AssetCategory.CRYPTO
          draft.add(Asset(id, category, verdict.stableFor, names = named.alone()))
        }
        decided[named] = Outcome.VERDICT_NEW
      }
      Verdict.MAP -> {
        draft.addName(verdict.asset!!, named)
        decided[named] = Outcome.VERDICT_MAP
      }
      Verdict.LEAVE -> {
        draft.leave(named, verdict.reason!!)
        decided[named] = Outcome.VERDICT_LEAVE
      }
    }
  }
  // A stablecoin can be stable for an asset that a later verdict makes, so this is checked at the
  // end.
  for (verdict in verdicts.filter { it.verdict == Verdict.NEW && it.stableFor != null }) {
    if (draft.asset(verdict.stableFor!!) == null) {
      problems +=
          "${Named(verdict.provider, verdict.name)}: it is stable for ${verdict.stableFor}, " +
              "which is not an asset"
    }
  }
  if (problems.isNotEmpty()) throw RefusedVerdicts(problems)
  return decided
}

/** What is wrong with [verdict], given the present state of [draft], or null if nothing is. */
private fun problemOf(
    verdict: Verdict,
    draft: Draft,
    observed: Map<String, ObservedNames>,
): String? {
  val named = Named(verdict.provider, verdict.name)
  val names = observed[verdict.provider] ?: return "there is no observation of ${verdict.provider}"
  if (verdict.name !in names.all) return "${verdict.provider} uses no such name"
  val mapped = draft.mapped(named)
  val left = draft.reasonLeft(named)
  fun unwanted(vararg fields: Pair<String, String?>) =
      fields
          .filter { it.second != null }
          .map { it.first }
          .takeIf { it.isNotEmpty() }
          ?.let { "a verdict of ${verdict.verdict} takes no ${it.joinToString(" and no ")}" }

  return when (verdict.verdict) {
    Verdict.LEAVE ->
        unwanted(
            "asset" to verdict.asset,
            "category" to verdict.category,
            "stableFor" to verdict.stableFor,
        )
            ?: when {
              verdict.reason.isNullOrBlank() -> "a verdict of leave has a reason"
              mapped != null -> "it is mapped to ${mapped.id}, and a mapping is never removed"
              else -> null
            }
    Verdict.MAP -> {
      val id = verdict.asset
      val asset = id?.let(draft::asset)
      unwanted(
          "category" to verdict.category,
          "stableFor" to verdict.stableFor,
          "reason" to verdict.reason,
      )
          ?: when {
            id == null -> "a verdict of map has an asset"
            asset == null -> "$id is not an asset: a verdict of new makes one"
            mapped != null && mapped.id != id ->
                "it is mapped to ${mapped.id}, and a mapping is never removed"
            mapped != null -> null
            left != null -> "it is left as it is; take it out of left-as-is.json first"
            else -> null
          }
    }
    Verdict.NEW -> {
      val id = verdict.asset
      val existing = id?.let(draft::asset)
      val category = verdict.category ?: AssetCategory.CRYPTO.name
      unwanted("reason" to verdict.reason)
          ?: when {
            id == null -> "a verdict of new has an asset, which is the new identifier"
            category !in AssetCategory.entries.map { it.name } ->
                "$category is not a category: there are ${AssetCategory.entries.joinToString()}"
            existing != null && mapped?.id == id -> null
            mapped != null -> "it is mapped to ${mapped.id}, and a mapping is never removed"
            left != null -> "it is left as it is; take it out of left-as-is.json first"
            existing != null -> "$id is already an asset: a verdict of map adds a name to it"
            !isIdentifier(id) -> "$id cannot be an identifier"
            category == AssetCategory.FIAT.name && id !in FIAT_CODES ->
                "$id is not a fiat currency's code"
            category != AssetCategory.FIAT.name && id in FIAT_CODES ->
                "$id is a fiat currency's code, which nothing else takes"
            category == AssetCategory.STABLECOIN.name && verdict.stableFor == null ->
                "a stablecoin has a stableFor"
            category != AssetCategory.STABLECOIN.name && verdict.stableFor != null ->
                "only a stablecoin has a stableFor"
            else -> null
          }
    }
    else -> "${verdict.verdict} is not a verdict: there are map, new and leave"
  }
}
