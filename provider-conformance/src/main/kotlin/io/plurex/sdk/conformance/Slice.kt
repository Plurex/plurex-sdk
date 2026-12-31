package io.plurex.sdk.conformance

import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.ProviderEnvironment

/**
 * What a slice runs the suite against: a provider plugin's venue, which only reads market data, or
 * its host, which trades.
 */
enum class SliceTarget {
  VENUE,
  HOST;

  /** Every check that exists for this target. */
  val kinds: List<CheckKind>
    get() = if (this == VENUE) VenueChecks.KINDS else HostChecks.KINDS
}

/**
 * A skip that a slice accepts, and the reason. It matches a class of skip, one check, or both, and
 * only one kind of instrument when [instrumentType] names one. A skip that no [AcceptedSkip] of its
 * slice matches is unexpected, and the slice does not pass.
 */
data class AcceptedSkip(
    val reason: String,
    val skipClass: SkipClass? = null,
    val checkId: String? = null,
    val instrumentType: InstrumentType? = null,
) {
  init {
    require(skipClass != null || checkId != null) {
      "An accepted skip must name a class of skip or a check"
    }
    require(reason.isNotBlank()) { "An accepted skip must say why it is accepted" }
  }

  fun takes(checkId: String, type: InstrumentType?, why: SkipClass): Boolean =
      (skipClass == null || skipClass == why) &&
          (this.checkId == null || this.checkId == checkId) &&
          (instrumentType == null || instrumentType == type)
}

/**
 * One run of the suite with one set-up, and what the run is expected to cover. A provider plugin's
 * conformance is made of slices, and together they cover all of its surface ([ConformancePlan]).
 *
 * Every check selected by the slice's scopes and kinds of instrument is expected to pass. A skip is
 * not a pass: each skip that the slice accepts is listed in [accepts], with its reason. A slice
 * passes only when nothing failed and every skip was an accepted one ([judge]).
 */
data class Slice(
    /**
     * The slice's name, such as `test-spot-host`. You run the slice by this name, and its report is
     * named after it.
     */
    val name: String,
    val target: SliceTarget,
    val environment: ProviderEnvironment,
    /**
     * The components the slice covers, for an exchange that is split into components. Empty for any
     * other exchange.
     */
    val components: List<String> = emptyList(),
    /** Whether an order may trade. A venue's slice places no orders. */
    val trade: Boolean = false,
    /** The kinds of instrument to check; the suite checks a market of each kind. */
    val instrumentTypes: Set<InstrumentType>,
    /** The markets to check in. If empty, the suite picks one market of each kind of instrument. */
    val markets: List<Instrument> = emptyList(),
    /** The names of the scopes the slice runs: by default, every scope of its target. */
    val scopes: Set<String> = target.kinds.map { it.scope }.toSet(),
    val accepts: List<AcceptedSkip> = emptyList(),
    /**
     * Something the slice needs in order to run that you may not have yet, such as a key, described
     * in words.
     */
    val needs: String? = null,
    /**
     * Why the slice runs on production. Conformance is run outside production wherever possible, so
     * a slice on production must say why: no other environment can cover what it covers, it costs
     * nothing, or it only confirms what other slices cover. A slice on production with no reason is
     * refused.
     */
    val whyProduction: String? = null,
    /**
     * Whether the slice only repeats what other slices cover, as a host's slice on production does
     * once test environments cover the host. Such a confirmation is optional: it adds nothing to
     * coverage, and not running it leaves no gap.
     */
    val confirmation: Boolean = false,
) {
  init {
    require(environment != ProviderEnvironment.PROD || !whyProduction.isNullOrBlank()) {
      "$name runs on production but does not say why: run conformance off production " +
          "wherever you can"
    }
    require(Regex("[a-z0-9]+(-[a-z0-9]+)*").matches(name)) {
      "A slice name must be lower case words joined by hyphens, and '$name' is not"
    }
    require(target == SliceTarget.HOST || !trade) {
      "$name is a venue slice: it cannot place orders, so trade must be false"
    }
    require(instrumentTypes.isNotEmpty()) { "$name lists no kind of instrument" }
    val known = target.kinds.map { it.scope }.toSet()
    require(scopes.isNotEmpty() && known.containsAll(scopes)) {
      "$name names the unknown scopes ${scopes - known}: a " +
          "${target.name.lowercase()} has $known"
    }
    require(markets.all { it.type in instrumentTypes }) {
      "$name names a market whose kind of instrument the slice does not list"
    }
    val ids = target.kinds.map { it.id }.toSet()
    accepts
        .mapNotNull { it.checkId }
        .forEach {
          require(it in ids) { "$name accepts a skip of '$it', which is not a check of its target" }
        }
  }

  /** The slice with every skip of [skipClass] accepted, for [reason]. */
  fun accepting(skipClass: SkipClass, reason: String): Slice =
      copy(accepts = accepts + AcceptedSkip(reason, skipClass))

  /** The slice with a skip of the check [checkId] accepted, for [reason]. */
  fun accepting(
      checkId: String,
      reason: String,
      instrumentType: InstrumentType? = null,
      skipClass: SkipClass? = null,
  ): Slice = copy(accepts = accepts + AcceptedSkip(reason, skipClass, checkId, instrumentType))

  /**
   * Whether the slice is meant to cover the check [kind] in a market of [type], as far as can be
   * known before it runs. All of these must be true:
   *
   * - the slice is not a confirmation;
   * - it includes the check's scope and kind of instrument;
   * - it allows trading, if the check needs a trade;
   * - it does not accept a skip of that check by name.
   *
   * A skip that is accepted because the check does not apply ([DOES_NOT_APPLY]) still counts as
   * covered here, because only the run can find out whether the check applies.
   */
  fun expects(kind: CheckKind, type: InstrumentType?): Boolean =
      !confirmation &&
          kind.scope in scopes &&
          (!kind.perMarket || type in instrumentTypes) &&
          (trade || !kind.trades) &&
          accepts.none {
            it.checkId == kind.id &&
                it.skipClass !in DOES_NOT_APPLY &&
                (it.instrumentType == null || it.instrumentType == type)
          }

  /** The slice's verdict on a host's run. */
  fun judge(report: ConformanceReport): SliceVerdict =
      verdict(
          report.records.map {
            Ran(it.check.id, it.check.instrument, it.check.name, it.result, it.rollbackFailure)
          },
          report.fixtures,
          report.markets.map { it.instrument })

  /** The slice's verdict on a venue's run. */
  fun judge(report: VenueConformanceReport): SliceVerdict =
      verdict(
          report.records.map {
            Ran(it.check.id, it.check.instrument, it.check.name, it.result, null)
          },
          report.fixtures,
          report.markets.map { it.instrument })

  private class Ran(
      val id: String,
      val instrument: Instrument?,
      val name: String,
      val result: CheckResult,
      val rollbackFailure: Throwable?,
  )

  private fun verdict(
      ran: List<Ran>,
      fixtures: List<FixtureRecord>,
      checkedIn: List<Instrument>,
  ): SliceVerdict {
    val outcomes =
        ran.map { check ->
          val type = check.instrument?.type
          val result = check.result
          when {
            check.rollbackFailure != null ->
                CheckOutcome(
                    check.id,
                    type,
                    check.name,
                    Outcome.FAILED,
                    "its rollback failed: ${check.rollbackFailure.message}")
            result is CheckResult.Passed ->
                CheckOutcome(check.id, type, check.name, Outcome.PASSED, result.message)
            result is CheckResult.Failed ->
                CheckOutcome(check.id, type, check.name, Outcome.FAILED, result.message)
            else -> {
              result as CheckResult.Skipped
              val accepted = accepts.firstOrNull { it.takes(check.id, type, result.why) }
              CheckOutcome(
                  check.id,
                  type,
                  check.name,
                  if (accepted == null) Outcome.UNEXPECTED_SKIP else Outcome.SKIPPED,
                  result.reason,
                  result.why,
                  accepted?.reason)
            }
          }
        }
    val faults = buildList {
      fixtures.filter { it.failed }.forEach { add("${it.name}: ${it.outcome}") }
      // If no market was checked for one of the slice's kinds of instrument, that kind is not
      // covered.
      val had = checkedIn.map { it.type }.toSet()
      if (fixtures.none { it.failed }) {
        (instrumentTypes - had).forEach { add("No check ran in any $it market") }
      }
      if (outcomes.isEmpty() && isEmpty()) add("No check was run")
    }
    return SliceVerdict(this, outcomes, faults)
  }
}

/**
 * The classes of skip that mean a check does not apply: what it tests is not declared, or what is
 * declared leaves it nothing to try. Such a check is not a gap in a plugin's coverage. A check
 * skipped for any other reason was not covered.
 */
val DOES_NOT_APPLY: Set<SkipClass> = setOf(SkipClass.NOT_DECLARED, SkipClass.NOTHING_TO_CHECK)

/** The result of one check in a slice. A skip that the slice does not accept has its own value. */
enum class Outcome {
  PASSED,
  FAILED,
  SKIPPED,
  UNEXPECTED_SKIP,
}

/** One check of a slice's run, as the slice judges it. */
data class CheckOutcome(
    val id: String,
    /**
     * The kind of instrument of the market the check ran in; null for a check that is not tied to
     * one market.
     */
    val instrumentType: InstrumentType?,
    val name: String,
    val outcome: Outcome,
    val detail: String,
    val why: SkipClass? = null,
    /** Why the slice accepts the skip, when it does. */
    val accepted: String? = null,
)

/**
 * A slice's verdict on its run. The verdict [passes] when all of these are true:
 *
 * - the run could be set up;
 * - it checked a market of every kind of instrument in the slice;
 * - nothing failed;
 * - every skip was one the slice accepts.
 */
data class SliceVerdict(
    val slice: Slice,
    val outcomes: List<CheckOutcome>,
    /** What is wrong with the run as a whole, such as a kind of instrument that had no market. */
    val faults: List<String> = emptyList(),
) {
  private fun of(outcome: Outcome) = outcomes.filter { it.outcome == outcome }

  val failed: List<CheckOutcome>
    get() = of(Outcome.FAILED)

  val unexpectedSkips: List<CheckOutcome>
    get() = of(Outcome.UNEXPECTED_SKIP)

  val passes: Boolean
    get() = faults.isEmpty() && failed.isEmpty() && unexpectedSkips.isEmpty()

  /** The verdict in one line, in the form a plan uses to show a slice's last result. */
  val summary: String
    get() = buildString {
      append(if (passes) "Passed" else "FAILED")
      append(": ${of(Outcome.PASSED).size} passed, ${failed.size} failed, ")
      append("${of(Outcome.SKIPPED).size} skipped as accepted, ")
      append("${unexpectedSkips.size} skipped unexpectedly")
      if (faults.isNotEmpty()) append(", ${faults.size} fault(s) in the run")
    }

  fun format(): String = buildString {
    appendLine("slice ${slice.name}: $summary")
    faults.forEach { appendLine("FAULT            $it") }
    failed.forEach { appendLine("FAILED           ${it.id}${it.market()}: ${it.detail}") }
    unexpectedSkips.forEach {
      appendLine("UNEXPECTED SKIP  ${it.id}${it.market()} [${it.why}]: ${it.detail}")
    }
    of(Outcome.SKIPPED).forEach {
      appendLine("accepted skip    ${it.id}${it.market()} [${it.why}]: ${it.accepted}")
    }
  }

  private fun CheckOutcome.market() = instrumentType?.let { " ($it)" }.orEmpty()

  /** Fails unless the slice passes, saying what failed and what was skipped unexpectedly. */
  fun requirePasses() {
    if (!passes) throw AssertionError(format().trim())
  }
}
