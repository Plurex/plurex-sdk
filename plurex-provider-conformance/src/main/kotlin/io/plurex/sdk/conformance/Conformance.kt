package io.plurex.sdk.conformance

import io.plurex.sdk.conformance.checks.*
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.Market
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeSource
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

/** One check as it ran. */
data class CheckRecord(val check: Check, val result: CheckResult, val rollbackFailure: Throwable?) {
  val passed: Boolean
    get() = result is CheckResult.Passed && rollbackFailure == null

  val failed: Boolean
    get() = result is CheckResult.Failed || rollbackFailure != null
}

/**
 * What a run found. A host conforms when no check [failed] and every fixture was prepared and
 * restored.
 */
data class ConformanceReport(
    val hostId: String,
    val records: List<CheckRecord>,
    val fixtures: List<FixtureRecord> = emptyList(),
    /** The markets the checks traded and read in. */
    val markets: List<Market> = emptyList(),
    /** What the run found that is no check's result, such as a market it could not pick. */
    val notes: List<String> = emptyList(),
) {
  val failed: List<CheckRecord>
    get() = records.filter { it.failed }

  val skipped: List<CheckRecord>
    get() = records.filter { it.result is CheckResult.Skipped && !it.failed }

  val conforms: Boolean
    get() = failed.isEmpty() && fixtures.none { it.failed }

  fun format(): String = buildString {
    val passed = records.count { it.passed }
    appendLine("$hostId: $passed passed, ${failed.size} failed, ${skipped.size} skipped")
    appendLine("markets: ${markets.joinToString { it.instrument.toString() }.ifEmpty { "none" }}")
    notes.forEach { appendLine("note: $it") }
    for (fixture in fixtures) {
      val line =
          if (fixture.failed) "FAILED   ${fixture.name}: ${fixture.outcome}"
          else "passed   ${fixture.name}: ${fixture.outcome}"
      appendLine("[FIXTURE] $line")
    }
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
  /** What a report names a host by when its description could not be read. */
  const val UNDESCRIBED = "undescribed-host"

  /**
   * Runs every check against [host] on the account [credential] is for, one after another, and
   * reports what each found. Orders are placed on that account: use one kept for testing.
   *
   * The run first makes the account ready, with a [CleanAccountFixture] and a
   * [TradingLeverageFixture], and follows the streams the host declares for as long as the checks
   * run, so that the last checks can hold the streams to having reported what the others did.
   * [select] leaves a check out of the run.
   */
  suspend fun assess(
      host: ExecutionHost,
      credential: Credential,
      topOfBook: TopOfBookSource,
      config: ConformanceConfig = ConformanceConfig(),
      select: (Check) -> Boolean = { true },
  ): ConformanceReport = coroutineScope {
    // A host that cannot say what it is has a report like any other, and no check is run.
    val hostId =
        try {
          host.host.id
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          val failed = FixtureRecord("The host's description", "${e.message}", e)
          return@coroutineScope ConformanceReport(UNDESCRIBED, emptyList(), listOf(failed))
        }
    val selection =
        try {
          MarketSelector.select(host, credential, topOfBook, config)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          val failed = FixtureRecord("The markets to check in", "${e.message}", e)
          return@coroutineScope ConformanceReport(hostId, emptyList(), listOf(failed))
        }
    val markets = selection.markets
    val capabilities = host.host.capabilities
    val orderStream =
        StreamObserver { host.subscribeToOrders(credential) }
            .takeIf { capabilities.supportsSubscribeToOrders }
    val transactionStream =
        StreamObserver { host.subscribeToTransactions(credential) }
            .takeIf { capabilities.supportsSubscribeToTransactions }
    val context =
        CheckContext(
            host,
            credential,
            topOfBook,
            config,
            markets,
            orderStream = orderStream,
            transactionStream = transactionStream)

    val fixtures = listOf(CleanAccountFixture(), TradingLeverageFixture(selection.tradingLeverage))
    val prepared = mutableListOf<Pair<Fixture, String>>()
    val fixtureRecords = mutableListOf<FixtureRecord>()
    val records = mutableListOf<CheckRecord>()
    try {
      for (fixture in fixtures) {
        try {
          prepared += fixture to fixture.prepare(context)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          fixtureRecords += FixtureRecord(fixture.name, "${e.message}", e)
          break
        }
      }
      if (fixtureRecords.isEmpty()) {
        // The streams are followed from before the first check: a stream that does not open is
        // found by the check that reads what it reported.
        orderStream?.start(this)
        transactionStream?.start(this)
        orderStream?.await(config.streamPatience) { it.isNotEmpty() }
        transactionStream?.await(config.streamPatience) { it.isNotEmpty() }
        for (check in checks(markets).filter(select)) {
          if (records.isNotEmpty()) delay(config.pause)
          val result = guarded { check.run(context) }
          val rollbackFailure = runCatching { check.rollback(context) }.exceptionOrNull()
          if (rollbackFailure is CancellationException) throw rollbackFailure
          records += CheckRecord(check, result, rollbackFailure)
        }
      }
    } finally {
      orderStream?.stop()
      transactionStream?.stop()
      for ((fixture, did) in prepared.asReversed()) {
        fixtureRecords +=
            try {
              FixtureRecord(fixture.name, "$did; ${fixture.restore(context)}")
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              FixtureRecord(fixture.name, "${e.message}", e)
            }
      }
    }
    val inOrder =
        fixtureRecords.sortedBy { record -> fixtures.indexOfFirst { it.name == record.name } }
    ConformanceReport(hostId, records, inOrder, markets, selection.notes)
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
    add(BalanceConsistencyCheck())
    add(UnknownInstrumentCheck())
    add(LeverageAcrossMarketsCheck())

    for (market in markets) {
      add(LeverageSettingCheck(market))
      add(LeverageOutOfRangeCheck(market))
      add(PositionModeSettingCheck(market))
      add(UnofferedPositionModeCheck(market))
    }

    for (market in markets) {
      add(RestingLimitOrderCheck(market))
      add(ClosedOrdersListingCheck(market))
      add(GetOrdersCheck(market))
      add(TriggerLimitOrderCheck(market))
      add(HedgeModeLimitOrderCheck(market))
      add(OrderLeastSizeCheck(market))
      add(OrderSizeIncrementCheck(market))
      add(OrderPriceIncrementCheck(market))
      add(OrderLeastValueCheck(market))
      add(OrderPositionEffectCheck(market))
      add(InsufficientFundsCheck(market))
      add(DuplicateClientOrderIdCheck(market))
      add(CancelByClientOrderIdCheck(market))
      add(MarketOrderTradesCheck(market))
      add(LimitOrderFillsCheck(market))
      add(HedgeModePositionCheck(market))
      add(FillsCheck(market))
    }
    markets.firstOrNull()?.let { market ->
      add(CancelOrdersCheck(market, CancelOrdersCheck.By.IDS))
      add(CancelOrdersCheck(market, CancelOrdersCheck.By.CLIENT_ORDER_IDS))
      add(CancelOrdersCheck(market, CancelOrdersCheck.By.CLIENT_ORDER_IDS_FOR_INSTRUMENT))
    }
    markets.forEach { add(CancelAllOrdersInMarketCheck(it)) }
    add(CancelAllOrdersCheck())
    add(UnknownMarketOrderCheck())
    add(MissingOrderCheck())

    markets.firstOrNull()?.let { add(OrderStreamCheck(it)) }
    add(TransactionStreamCheck())

    add(TransactionsListingCheck())
    add(HistoryReachCheck())

    add(BadCredentialCheck())
    markets.firstOrNull()?.let { add(BadCredentialCommandCheck(it)) }
    add(BadCredentialStreamCheck())
    add(WrongCredentialCheck())

    // Last, once every order the run places has been placed.
    add(OrdersReportedByStreamCheck())
    add(TransactionsReportedByStreamCheck())
  }

  /** A check that throws what it should not is a failed check, not a failed run. */
  private suspend fun guarded(run: suspend () -> CheckResult): CheckResult {
    val started = TimeSource.Monotonic.markNow()
    return try {
      run()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      CheckResult.Failed(
          "Threw ${e::class.simpleName} after ${started.elapsedNow()}: ${e.message}", e)
    }
  }
}
