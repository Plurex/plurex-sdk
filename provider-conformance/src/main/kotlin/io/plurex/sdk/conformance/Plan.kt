package io.plurex.sdk.conformance

import io.plurex.sdk.execution.InstrumentType

/**
 * The result of a slice's last run, saved beside the run's report and read back by a plan: when it
 * ran, whether the slice passed, and the outcome of each check. It is saved as text, one line for
 * the slice and one for each check, so that a plan needs nothing but the files.
 */
data class SliceRecord(
    val slice: String,
    /** The day of the run, as `2026-12-03`. */
    val date: String,
    val passes: Boolean,
    val summary: String,
    val checks: List<Entry>,
) {
  data class Entry(
      val id: String,
      val instrumentType: InstrumentType?,
      val outcome: Outcome,
      val why: SkipClass?,
  )

  fun encode(): String = buildString {
    appendLine(listOf(slice, date, passes, summary).joinToString("\t"))
    checks.forEach {
      appendLine(
          listOf(it.id, it.instrumentType ?: "-", it.outcome, it.why ?: "-").joinToString("\t"))
    }
  }

  companion object {
    fun of(verdict: SliceVerdict, date: String): SliceRecord =
        SliceRecord(
            verdict.slice.name,
            date,
            verdict.passes,
            verdict.summary,
            verdict.outcomes.map { Entry(it.id, it.instrumentType, it.outcome, it.why) })

    /** The record that [text] holds, or null if it holds none that can be read. */
    fun decode(text: String): SliceRecord? =
        runCatching {
              val lines = text.lines().filter { it.isNotBlank() }
              val (slice, date, passes, summary) = lines.first().split("\t")
              SliceRecord(
                  slice,
                  date,
                  passes.toBooleanStrict(),
                  summary,
                  lines.drop(1).map { line ->
                    val (id, type, outcome, why) = line.split("\t")
                    Entry(
                        id,
                        type.takeIf { it != "-" }?.let(InstrumentType::valueOf),
                        Outcome.valueOf(outcome),
                        why.takeIf { it != "-" }?.let(SkipClass::valueOf))
                  })
            }
            .getOrNull()
  }
}

/** The coverage of one check across all the slices of a plan. */
enum class Coverage {
  /** A slice expected it to pass, and it did. */
  PASSED,
  /** A slice expected it to pass, and it failed or was skipped unexpectedly. */
  FAILED,
  /** A slice expects it to pass, and none of those slices has a recorded run. */
  NOT_RUN,
  /**
   * Every run that could have checked it found that it does not apply: the plugin does not declare
   * it, or what it declares leaves nothing to check.
   */
  DOES_NOT_APPLY,
  /** No slice expects it to pass. */
  NOT_COVERED,
}

/**
 * One check and its coverage. A check that is made for each market has one of these for each kind
 * of instrument.
 */
data class CheckCoverage(
    val target: SliceTarget,
    val kind: CheckKind,
    val instrumentType: InstrumentType?,
    /**
     * The component that the kind of instrument belongs to, for an exchange split into components.
     */
    val component: String?,
    /** The slices that expect it to pass, in the plan's order. */
    val slices: List<String>,
    val coverage: Coverage,
)

/**
 * A part of a provider plugin that no check can test, because its code is not written yet. It
 * counts as a gap for as long as the plan declares it.
 */
data class NotBuilt(val what: String, val reason: String)

/** One thing, described in words, that stops a provider plugin from being fully covered. */
data class Gap(
    val where: String,
    val why: String,
    /**
     * The checks that make up the gap, grouped by part of the surface. Empty for a part that is not
     * built.
     */
    val checks: List<String> = emptyList(),
)

/**
 * A provider plugin's conformance: its slices, in the order they run, and what they cover together.
 * A check is covered when a slice in any environment expects it to pass and it has passed.
 * Conformance is run outside production wherever possible. Nothing has to be covered on production,
 * and a slice that runs there says why.
 *
 * [component] returns the component that a kind of instrument belongs to, for an exchange that is
 * split into components. By default it returns null, and then nothing is counted per component.
 */
class ConformancePlan(
    val providerId: String,
    val slices: List<Slice>,
    val notBuilt: List<NotBuilt> = emptyList(),
    private val component: (InstrumentType) -> String? = { null },
) {
  init {
    val twice = slices.groupBy { it.name }.filterValues { it.size > 1 }.keys
    require(twice.isEmpty()) { "Some slices of $providerId share a name: $twice" }
  }

  fun slice(name: String): Slice =
      slices.firstOrNull { it.name == name }
          ?: throw IllegalArgumentException(
              "$providerId has no slice named '$name': its slices are " +
                  "${slices.joinToString { it.name }}")

  /**
   * The coverage of each check. [results] holds the last record of each slice that has one, by the
   * slice's name. The result includes the checks of every target that the plan has a slice for. A
   * check made for each market is counted once for each kind of instrument that the slices of that
   * target cover.
   */
  fun coverage(results: Map<String, SliceRecord> = emptyMap()): List<CheckCoverage> =
      SliceTarget.entries.flatMap { target ->
        val of = slices.filter { it.target == target }
        val types = InstrumentType.entries.filter { type -> of.any { type in it.instrumentTypes } }
        if (of.isEmpty()) emptyList()
        else
            target.kinds.flatMap { kind ->
              (if (kind.perMarket) types else listOf(null)).map { type ->
                val expecting = of.filter { it.expects(kind, type) }
                CheckCoverage(
                    target,
                    kind,
                    type,
                    type?.let(component),
                    expecting.map { it.name },
                    standing(target, kind, type, expecting, results))
              }
            }
      }

  private fun standing(
      target: SliceTarget,
      kind: CheckKind,
      type: InstrumentType?,
      expecting: List<Slice>,
      results: Map<String, SliceRecord>,
  ): Coverage {
    if (expecting.isEmpty()) return Coverage.NOT_COVERED
    val found =
        expecting.map { slice ->
          val record = results[slice.name] ?: return@map Coverage.NOT_RUN
          val entries = record.checks.filter { it.id == kind.id && it.instrumentType == type }
          when {
            // A venue's run leaves out the checks of anything the venue does not declare. A host's
            // run makes every check, so a missing one was left out of the run and is not covered.
            entries.isEmpty() ->
                if (target == SliceTarget.VENUE) Coverage.DOES_NOT_APPLY else Coverage.NOT_COVERED
            entries.any { it.outcome == Outcome.FAILED || it.outcome == Outcome.UNEXPECTED_SKIP } ->
                Coverage.FAILED
            entries.all { it.outcome == Outcome.PASSED } -> Coverage.PASSED
            entries.all { it.outcome == Outcome.PASSED || it.why in DOES_NOT_APPLY } ->
                if (entries.any { it.outcome == Outcome.PASSED }) Coverage.PASSED
                else Coverage.DOES_NOT_APPLY
            else -> Coverage.NOT_COVERED
          }
        }
    // When a run finds that a check does not apply, that holds for the kinds of instrument in that
    // run. A slice that has not run yet may still find that the check applies to other kinds.
    val ran = expecting.filter { it.name in results }.flatMap { it.instrumentTypes }.toSet()
    val pending = expecting.any { it.name !in results && !ran.containsAll(it.instrumentTypes) }
    return when {
      Coverage.FAILED in found -> Coverage.FAILED
      Coverage.PASSED in found -> Coverage.PASSED
      Coverage.DOES_NOT_APPLY in found && !pending -> Coverage.DOES_NOT_APPLY
      Coverage.NOT_RUN in found -> Coverage.NOT_RUN
      else -> Coverage.NOT_COVERED
    }
  }

  /**
   * What stops the plugin from being fully covered. Each of these is one gap:
   *
   * - a part that is not built;
   * - a slice whose last run did not pass;
   * - the checks that wait for slices that have not run, grouped by what those slices need;
   * - the checks that no slice covers.
   *
   * A check of something the plugin does not declare is not a gap. A check that has simply not been
   * run is. When the list is empty, the plugin is fully covered.
   */
  fun gaps(results: Map<String, SliceRecord> = emptyMap()): List<Gap> = buildList {
    notBuilt.forEach { add(Gap(it.what, "not built: ${it.reason}")) }
    val open = coverage(results).filter { it.coverage !in SETTLED }
    slices
        .mapNotNull { results[it.name] }
        .filter { !it.passes }
        .forEach { record ->
          val failed = open.filter { it.coverage == Coverage.FAILED && record.slice in it.slices }
          add(
              Gap(
                  "slice `${record.slice}`",
                  "its last run did not pass (${record.date}): ${record.summary}",
                  surfaces(failed, named = true)))
        }
    // A check waits only for the slices that expect it and have no recorded run. It does not wait
    // for slices that ran and found nothing to check.
    open
        .filter { it.coverage == Coverage.NOT_RUN }
        .groupBy { cell ->
          val waiting = cell.slices.filter { it !in results }
          waiting.mapNotNull { slice(it).needs }.distinct().ifEmpty { waiting }
        }
        .forEach { (_, group) ->
          val waiting =
              slices
                  .map { it.name }
                  .filter { name -> name !in results && group.any { name in it.slices } }
          val needs = waiting.mapNotNull { slice(it).needs }.distinct().joinToString("; or ")
          add(
              Gap(
                  "not run: ${waiting.joinToString { "`$it`" }}",
                  "${counted(group.size)} wait on " +
                      (if (waiting.size == 1) "this slice" else "these slices") +
                      if (needs.isEmpty()) ""
                      else ". ${if (waiting.size == 1) "It needs" else "They need"} $needs",
                  surfaces(group, named = false)))
        }
    val uncovered = open.filter { it.coverage == Coverage.NOT_COVERED }
    if (uncovered.isNotEmpty())
        add(
            Gap(
                "covered by no slice",
                "${counted(uncovered.size)} that no slice expects to pass, or that every run " +
                    "skipped or left out",
                surfaces(uncovered, named = true)))
  }

  private fun counted(checks: Int) = "$checks ${if (checks == 1) "check" else "checks"}"

  /**
   * The checks of [cells] with one line for each part of the surface. If [named] is true and there
   * are at most [LISTED] checks, the line names them. Otherwise it counts them by scope.
   */
  private fun surfaces(cells: List<CheckCoverage>, named: Boolean): List<String> =
      cells
          .groupBy { listOfNotNull(it.target.name.lowercase(), it.component).joinToString(", ") }
          .map { (surface, group) ->
            val ids = group.map { it.kind.id }.distinct()
            val said =
                if (named && ids.size <= LISTED) ids.joinToString()
                else
                    group
                        .groupBy { it.kind.scope }
                        .entries
                        .joinToString { (scope, of) -> "$scope ${of.size}" }
            "$surface: $said"
          }

  /** `Fully covered` or `Gaps`, taking every slice in every environment together. */
  fun status(results: Map<String, SliceRecord> = emptyMap()): String =
      if (gaps(results).isEmpty()) FULLY_COVERED else GAPS

  /**
   * The plan as markdown, for a provider plugin's `CONFORMANCE.md`. It shows the status and the
   * gaps, the coverage of each part of the surface, and each slice. The last result of each slice
   * comes at the end. That part does not belong in `CONFORMANCE.md`, because each result is kept in
   * the slice's own file.
   */
  fun markdown(results: Map<String, SliceRecord> = emptyMap()): String = buildString {
    val gaps = gaps(results)
    appendLine("**${status(results)}**")
    if (gaps.isNotEmpty()) appendLine()
    gaps.forEach { gap ->
      appendLine("- **${gap.where}:** ${gap.why}")
      gap.checks.forEach { appendLine("  - $it") }
    }
    appendLine()
    appendLine(
        "| Surface | Slices that cover it | Checks | Passed | Failed | Not run | Not covered | " +
            "Does not apply |")
    appendLine("|---|---|---|---|---|---|---|---|")
    val cells = coverage(results)
    val split = cells.any { it.component != null }
    cells
        .groupBy { it.target to (it.component ?: if (it.instrumentType == null) null else "") }
        .forEach { (part, group) ->
          val (target, component) = part
          val surface =
              target.name.lowercase() +
                  when {
                    component == null -> ", not tied to one market"
                    !split -> ", in each kind of market"
                    else -> ", $component"
                  }
          val covering = slices.map { it.name }.filter { name -> group.any { name in it.slices } }
          fun count(coverage: Coverage) = group.count { it.coverage == coverage }
          appendLine(
              "| $surface | ${covering.joinToString { "`$it`" }.ifEmpty { "none" }} | " +
                  "${group.size} | ${count(Coverage.PASSED)} | ${count(Coverage.FAILED)} | " +
                  "${count(Coverage.NOT_RUN)} | ${count(Coverage.NOT_COVERED)} | " +
                  "${count(Coverage.DOES_NOT_APPLY)} |")
        }
    appendLine()
    appendLine("| Slice | Target | ENV | Components | Trading | Role |")
    appendLine("|---|---|---|---|---|---|")
    for (slice in slices) {
      val trading = if (slice.target == SliceTarget.VENUE) "-" else if (slice.trade) "on" else "off"
      val role =
          (if (slice.confirmation) "optional confirmation" else "coverage") +
              slice.whyProduction?.let { ": $it" }.orEmpty()
      appendLine(
          "| `${slice.name}` | ${slice.target.name.lowercase()} | ${slice.environment} | " +
              "${slice.components.joinToString().ifEmpty { "-" }} | $trading | $role |")
    }
    appendLine()
    appendLine("Last results:")
    appendLine()
    for (slice in slices) {
      val last = results[slice.name]?.let { "${it.summary}, ${it.date}" } ?: "Not run"
      appendLine("- `${slice.name}`: $last")
    }
  }

  companion object {
    const val FULLY_COVERED = "Fully covered"
    const val GAPS = "Gaps"

    /** The most checks of one part that are named. Above this they are counted by scope. */
    private const val LISTED = 4

    private val SETTLED = setOf(Coverage.PASSED, Coverage.DOES_NOT_APPLY)
  }
}
