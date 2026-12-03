package io.plurex.sdk.conformance

import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.ProviderEnvironment

/** What a slice runs the suite against: a provider's venue, which only reads, or its host. */
enum class SliceTarget {
  VENUE,
  HOST;

  /** Every check there is of this target. */
  val kinds: List<CheckKind>
    get() = if (this == VENUE) VenueChecks.KINDS else HostChecks.KINDS
}

/**
 * A skip a slice accepts, and why. It is of a class of skip, of one check, or of both, and of one
 * kind of instrument where [instrumentType] says so. A skip no [AcceptedSkip] of its slice takes is
 * unexpected, and its slice does not pass.
 */
data class AcceptedSkip(
    val reason: String,
    val skipClass: SkipClass? = null,
    val checkId: String? = null,
    val instrumentType: InstrumentType? = null,
) {
  init {
    require(skipClass != null || checkId != null) { "An accepted skip names a class or a check" }
    require(reason.isNotBlank()) { "An accepted skip says why it is accepted" }
  }

  fun takes(checkId: String, type: InstrumentType?, why: SkipClass): Boolean =
      (skipClass == null || skipClass == why) &&
          (this.checkId == null || this.checkId == checkId) &&
          (instrumentType == null || instrumentType == type)
}

/**
 * One run of the suite against one set-up, and what it is expected to cover: a provider's
 * conformance is made of slices, and the whole of its surface is covered by them together
 * ([ConformancePlan]).
 *
 * The expectation is that every check the slice's scopes and kinds of instrument select passes. A
 * skip is not a pass: each one the slice accepts is named in [accepts], with its reason, and a
 * slice passes only when nothing failed and nothing was skipped beyond those ([judge]).
 */
data class Slice(
    /** What the slice is known by, its report is named for and it is run by: `test-spot-host`. */
    val name: String,
    val target: SliceTarget,
    val environment: ProviderEnvironment,
    /** The components it is of, for an exchange split into them; empty for one that is not. */
    val components: List<String> = emptyList(),
    /** Whether an order may trade. A venue's slice places none. */
    val trade: Boolean = false,
    /** The kinds of instrument a market of each is checked in. */
    val instrumentTypes: Set<InstrumentType>,
    /** The markets to check in; empty leaves the suite to pick one of each kind. */
    val markets: List<Instrument> = emptyList(),
    /** The scopes it runs, by name: every scope of its target unless it says otherwise. */
    val scopes: Set<String> = target.kinds.map { it.scope }.toSet(),
    val accepts: List<AcceptedSkip> = emptyList(),
    /** What the slice cannot be run without and may not be had yet, such as a key, in words. */
    val needs: String? = null,
    /**
     * Why the slice is on production. Conformance is run off production wherever it can be, and a
     * slice on production says why it is there: no other environment can cover what it covers, or
     * it costs nothing, or it only confirms what others cover. A slice on production with no reason
     * is refused.
     */
    val whyProduction: String? = null,
    /**
     * Whether the slice only repeats what other slices cover, as a host's slice on production does
     * once the test environments cover the host. A confirmation is optional: it counts toward no
     * coverage, and not having run it is no gap.
     */
    val confirmation: Boolean = false,
) {
  init {
    require(environment != ProviderEnvironment.PROD || !whyProduction.isNullOrBlank()) {
      "$name is on production and does not say why: conformance is run off production wherever " +
          "it can be"
    }
    require(Regex("[a-z0-9]+(-[a-z0-9]+)*").matches(name)) {
      "A slice's name is lower case words joined by hyphens, and '$name' is not"
    }
    require(target == SliceTarget.HOST || !trade) { "$name is a venue's slice: it places no order" }
    require(instrumentTypes.isNotEmpty()) { "$name names no kind of instrument" }
    val known = target.kinds.map { it.scope }.toSet()
    require(scopes.isNotEmpty() && known.containsAll(scopes)) {
      "$name names the scopes ${scopes - known}, and a ${target.name.lowercase()} has $known"
    }
    require(markets.all { it.type in instrumentTypes }) {
      "$name names a market of a kind of instrument it is not of"
    }
    val ids = target.kinds.map { it.id }.toSet()
    accepts
        .mapNotNull { it.checkId }
        .forEach {
          require(it in ids) { "$name accepts a skip of '$it', which is no check of its target" }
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
   * Whether the slice is there to cover the check [kind] in a market of [type], as far as can be
   * said before it is run: it is no confirmation, the check's scope and kind of instrument are the
   * slice's, the check does not need a trade the slice does not allow, and the slice accepts no
   * skip of it by name. A skip accepted because the check does not apply ([DOES_NOT_APPLY]) is left
   * to the run to find.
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

  /** What the slice makes of a host's run. */
  fun judge(report: ConformanceReport): SliceVerdict =
      verdict(
          report.records.map {
            Ran(it.check.id, it.check.instrument, it.check.name, it.result, it.rollbackFailure)
          },
          report.fixtures,
          report.markets.map { it.instrument })

  /** What the slice makes of a venue's run. */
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
      // A kind of instrument the slice is of and no market was checked in is not covered at all.
      val had = checkedIn.map { it.type }.toSet()
      if (fixtures.none { it.failed }) {
        (instrumentTypes - had).forEach { add("No market of the kind $it was checked in") }
      }
      if (outcomes.isEmpty() && isEmpty()) add("No check was run")
    }
    return SliceVerdict(this, outcomes, faults)
  }
}

/**
 * The classes of skip that say a check does not apply to what was run: it is not declared, or what
 * is declared leaves nothing to try. A check that does not apply is no gap in a provider's
 * coverage; one skipped for any other reason was not covered.
 */
val DOES_NOT_APPLY: Set<SkipClass> = setOf(SkipClass.NOT_DECLARED, SkipClass.NOTHING_TO_CHECK)

/** What became of one check in a slice. A skip the slice did not accept is its own outcome. */
enum class Outcome {
  PASSED,
  FAILED,
  SKIPPED,
  UNEXPECTED_SKIP,
}

/** One check of a slice's run, as the slice judges it. */
data class CheckOutcome(
    val id: String,
    /** The kind of instrument of the market it was of; null for a check of no one market. */
    val instrumentType: InstrumentType?,
    val name: String,
    val outcome: Outcome,
    val detail: String,
    val why: SkipClass? = null,
    /** Why the slice accepts the skip, for one it accepts. */
    val accepted: String? = null,
)

/**
 * What a slice makes of its run. It [passes] when the run could be set up and was of every kind of
 * instrument the slice is of, nothing failed, and nothing was skipped that the slice does not
 * accept.
 */
data class SliceVerdict(
    val slice: Slice,
    val outcomes: List<CheckOutcome>,
    /** What is wrong with the run as a whole, such as a kind of instrument with no market. */
    val faults: List<String> = emptyList(),
) {
  private fun of(outcome: Outcome) = outcomes.filter { it.outcome == outcome }

  val failed: List<CheckOutcome>
    get() = of(Outcome.FAILED)

  val unexpectedSkips: List<CheckOutcome>
    get() = of(Outcome.UNEXPECTED_SKIP)

  val passes: Boolean
    get() = faults.isEmpty() && failed.isEmpty() && unexpectedSkips.isEmpty()

  /** The verdict in one line, as a plan shows a slice's last result. */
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

  /** Fails, saying what failed and what was skipped unexpectedly, unless the slice passes. */
  fun requirePasses() {
    if (!passes) throw AssertionError(format().trim())
  }
}
