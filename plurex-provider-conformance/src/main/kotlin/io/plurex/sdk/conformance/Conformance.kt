package io.plurex.sdk.conformance

import io.plurex.sdk.conformance.checks.BadCredentialCheck
import io.plurex.sdk.conformance.checks.HostDescriptionCheck
import io.plurex.sdk.conformance.checks.MarginStatesCheck
import io.plurex.sdk.conformance.checks.MarketStateCheck
import io.plurex.sdk.conformance.checks.MarketsListingCheck
import io.plurex.sdk.conformance.checks.MissingOrderCheck
import io.plurex.sdk.conformance.checks.OpenPositionsCheck
import io.plurex.sdk.conformance.checks.OrderSizeIncrementCheck
import io.plurex.sdk.conformance.checks.RestingLimitOrderCheck
import io.plurex.sdk.conformance.checks.UnsupportedReadsCheck
import io.plurex.sdk.conformance.checks.WalletsCheck
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.Market
import kotlin.time.TimeSource

/** One check as it ran. */
data class CheckRecord(val check: Check, val result: CheckResult, val rollbackFailure: Throwable?) {
  val passed: Boolean
    get() = result is CheckResult.Passed && rollbackFailure == null

  val failed: Boolean
    get() = result is CheckResult.Failed || rollbackFailure != null
}

/** What a run found. A host conforms when nothing [failed]. */
data class ConformanceReport(val hostId: String, val records: List<CheckRecord>) {
  val failed: List<CheckRecord>
    get() = records.filter { it.failed }

  val conforms: Boolean
    get() = failed.isEmpty()

  fun format(): String = buildString {
    val passed = records.count { it.passed }
    val skipped = records.count { it.result is CheckResult.Skipped && !it.failed }
    appendLine("$hostId: $passed passed, ${failed.size} failed, $skipped skipped")
    for (record in records) {
      val line =
          when (val result = record.result) {
            is CheckResult.Passed -> "passed   ${record.check.name}: ${result.message}"
            is CheckResult.Failed -> "FAILED   ${record.check.name}: ${result.message}"
            is CheckResult.Skipped -> "skipped  ${record.check.name}: ${result.reason}"
          }
      appendLine("[${record.check.scope}] $line")
      record.rollbackFailure?.let { appendLine("         its rollback failed: ${it.message}") }
    }
  }
}

object Conformance {
  /**
   * Runs every check against [host] on the account [credential] is for, one after another, and
   * reports what each found. Orders are placed on that account: use one kept for testing.
   */
  suspend fun assess(
      host: ExecutionHost,
      credential: Credential,
      topOfBook: TopOfBookSource,
      config: ConformanceConfig = ConformanceConfig(),
  ): ConformanceReport {
    val markets = config.markets.ifEmpty { firstMarketOfEachType(host) }
    val context = CheckContext(host, credential, topOfBook, config, markets)
    val records =
        checks(markets).map { check ->
          val result = context.guarded { check.run(context) }
          val rollbackFailure = runCatching { check.rollback(context) }.exceptionOrNull()
          CheckRecord(check, result, rollbackFailure)
        }
    return ConformanceReport(host.host.id, records)
  }

  /** The checks, in the order they run. */
  fun checks(markets: List<Market>): List<Check> = buildList {
    add(HostDescriptionCheck())
    add(MarketsListingCheck())
    add(UnsupportedReadsCheck())
    add(WalletsCheck())
    add(OpenPositionsCheck())
    add(MarginStatesCheck())
    markets.forEach { add(MarketStateCheck(it)) }
    markets.forEach { add(RestingLimitOrderCheck(it)) }
    markets.forEach { add(OrderSizeIncrementCheck(it)) }
    add(MissingOrderCheck())
    add(BadCredentialCheck())
  }

  private suspend fun firstMarketOfEachType(host: ExecutionHost): List<Market> =
      host
          .listEvery { cursor -> host.listMarkets(cursor = cursor) }
          .groupBy { it.instrument.type }
          .values
          .map { it.first() }

  /** A check that throws what it should not is a failed check, not a failed run. */
  private suspend fun CheckContext.guarded(run: suspend () -> CheckResult): CheckResult {
    val started = TimeSource.Monotonic.markNow()
    return try {
      run()
    } catch (e: Exception) {
      CheckResult.Failed(
          "Threw ${e::class.simpleName} after ${started.elapsedNow()}: ${e.message}", e)
    }
  }
}
