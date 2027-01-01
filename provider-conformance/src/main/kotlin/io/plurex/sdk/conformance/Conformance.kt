package io.plurex.sdk.conformance

import io.plurex.sdk.conformance.checks.*
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.Market
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

/** One check and its result in a run. */
data class CheckRecord(val check: Check, val result: CheckResult, val rollbackFailure: Throwable?) {
  val passed: Boolean
    get() = result is CheckResult.Passed && rollbackFailure == null

  val failed: Boolean
    get() = result is CheckResult.Failed || rollbackFailure != null
}

/**
 * What a run found. [nothingFailed] says that the host did nothing wrong in what was checked. A
 * host [conforms] only when every check that applies to it was also made: none is [notCovered] or
 * [leftOut], and no kind of instrument is [notChecked]. For a run that is not meant to cover
 * everything, a [Slice] says what it covers.
 */
data class ConformanceReport(
    val hostId: String,
    val records: List<CheckRecord>,
    val fixtures: List<FixtureRecord> = emptyList(),
    /** The markets the checks traded and read in. */
    val markets: List<Market> = emptyList(),
    /** Findings of the run that belong to no check, such as a market it could not pick. */
    val notes: List<String> = emptyList(),
    /** The names of the checks that the run was told to leave out. */
    val leftOut: List<String> = emptyList(),
    /** The kinds of instrument that the host lists and that no market was checked of. */
    val notChecked: Set<InstrumentType> = emptySet(),
) {
  val failed: List<CheckRecord>
    get() = records.filter { it.failed }

  val skipped: List<CheckRecord>
    get() = records.filter { it.result is CheckResult.Skipped && !it.failed }

  /**
   * The checks that were skipped although they may apply, such as one that lets an order trade in a
   * run where no order may.
   */
  val notCovered: List<CheckRecord>
    get() = skipped.filter { (it.result as CheckResult.Skipped).why !in DOES_NOT_APPLY }

  /** Whether no check failed, and every fixture was prepared and restored. */
  val nothingFailed: Boolean
    get() = failed.isEmpty() && fixtures.none { it.failed }

  val conforms: Boolean
    get() =
        nothingFailed &&
            markets.isNotEmpty() &&
            notCovered.isEmpty() &&
            leftOut.isEmpty() &&
            notChecked.isEmpty()

  /**
   * What the run did not cover, in words, when nothing failed and the host still does not conform.
   */
  val notFull: String?
    get() =
        if (!nothingFailed || conforms) null
        else
            "not a full run: ${markets.size} markets checked, ${notCovered.size} checks skipped " +
                "that may apply, ${leftOut.size} left out" +
                if (notChecked.isEmpty()) "" else ", no ${notChecked.joinToString()} market checked"

  fun format(): String = buildString {
    val passed = records.count { it.passed }
    appendLine("$hostId: $passed passed, ${failed.size} failed, ${skipped.size} skipped")
    notFull?.let { appendLine(it) }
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
  /** The name a report gives a host whose description could not be read. */
  const val UNDESCRIBED = "undescribed-host"

  /**
   * Runs every check against [host], one after another, on the account that [credential] belongs
   * to, and reports what each found. The checks place orders on that account, so use an account
   * kept for testing.
   *
   * The run first prepares the account with a [CleanAccountFixture] and a [TradingLeverageFixture].
   * It follows the streams that the host declares for as long as the checks run. The last checks
   * can then confirm that the streams reported what the other checks did. A check for which
   * [select] returns false is left out of the run.
   */
  suspend fun assess(
      host: ExecutionHost,
      credential: Credential,
      topOfBook: TopOfBookSource,
      config: ConformanceConfig = ConformanceConfig(),
      select: (Check) -> Boolean = { true },
  ): ConformanceReport = coroutineScope {
    // If the host cannot describe itself, still return a report, but run no checks.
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
          host.refreshMarkets(Duration.INFINITE)
          MarketSelector.select(host, credential, topOfBook, config)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          val failed = FixtureRecord("The markets the checks run in", "${e.message}", e)
          return@coroutineScope ConformanceReport(hostId, emptyList(), listOf(failed))
        }
    val markets = selection.markets
    // If the markets cannot be listed, the check of the listing says so.
    val listed =
        try {
          host.listEvery { host.listMarkets(cursor = it) }.map { it.instrument.type }.toSet()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          emptySet()
        }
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

    val (selected, leftOut) = checks(markets).partition(select)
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
        // Follow the streams from before the first check. If a stream does not open, the check that
        // reads its messages reports it.
        orderStream?.start(this)
        transactionStream?.start(this)
        orderStream?.await(config.streamPatience) { it.isNotEmpty() }
        transactionStream?.await(config.streamPatience) { it.isNotEmpty() }
        for (check in selected) {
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
    ConformanceReport(
        hostId,
        records,
        inOrder,
        markets,
        selection.notes,
        leftOut.map { it.name },
        listed - markets.map { it.instrument.type }.toSet())
  }

  /** The checks, in the order they run. */
  fun checks(markets: List<Market>): List<Check> = buildList {
    add(HostDescriptionCheck())
    add(MarketsListingCheck())
    add(UnsupportedReadsCheck())

    add(WalletsCheck())
    add(OpenPositionsCheck())
    add(MarginStatesCheck())
    markets.forEach { add(MarketStateCheck(it).of(it)) }
    add(BalanceConsistencyCheck())
    add(UnknownInstrumentCheck())
    add(LeverageAcrossMarketsCheck())

    for (market in markets) {
      add(LeverageSettingCheck(market).of(market))
      add(LeverageOutOfRangeCheck(market).of(market))
      add(PositionModeSettingCheck(market).of(market))
      add(UnofferedPositionModeCheck(market).of(market))
    }

    for (market in markets) {
      add(RestingLimitOrderCheck(market).of(market))
      add(ClosedOrdersListingCheck(market).of(market))
      add(GetOrdersCheck(market).of(market))
      add(TriggerLimitOrderCheck(market).of(market))
      add(HedgeModeLimitOrderCheck(market).of(market))
      add(OrderMinimumSizeCheck(market).of(market))
      add(OrderSizeIncrementCheck(market).of(market))
      add(OrderPriceIncrementCheck(market).of(market))
      add(OrderMinimumValueCheck(market).of(market))
      add(OrderPositionEffectCheck(market).of(market))
      add(InsufficientFundsCheck(market).of(market))
      add(DuplicateClientOrderIdCheck(market).of(market))
      add(CancelByClientOrderIdCheck(market).of(market))
      add(UnofferedOrderOptionCheck(market).of(market))
      add(PostOnlyOrderCheck(market).of(market))
      add(UnfilledLimitOrderCheck(market).of(market))
      add(MarketOrderTradesCheck(market).of(market))
      add(LimitOrderFillsCheck(market).of(market))
      add(FillOrKillOrderCheck(market).of(market))
      add(UnofferedMarketOrderCheck(market).of(market))
      add(PostOnlyOrderAtTheTouchCheck(market).of(market))
      add(HedgeModePositionCheck(market).of(market))
      add(TriggerMarketOrderCheck(market).of(market))
      add(TriggerMarketOrderFiresCheck(market).of(market))
      add(TriggerLimitOrderFiresCheck(market).of(market))
      add(FillsCheck(market).of(market))
    }
    markets.firstOrNull()?.let { market ->
      add(CancelOrdersCheck(market, CancelOrdersCheck.By.IDS))
      add(CancelOrdersCheck(market, CancelOrdersCheck.By.CLIENT_ORDER_IDS))
      add(CancelOrdersCheck(market, CancelOrdersCheck.By.CLIENT_ORDER_IDS_FOR_INSTRUMENT))
    }
    markets.forEach { add(CancelAllOrdersInMarketCheck(it).of(it)) }
    add(CancelAllOrdersCheck())
    add(UnsupportedCommandsCheck())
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

    // These come last, after the run has placed all its orders.
    add(OrdersReportedByStreamCheck())
    add(TransactionsReportedByStreamCheck())
  }

  /** Records the market of a check that is made once for each market. */
  private fun Check.of(market: Market): Check = apply { instrument = market.instrument }

  /** Runs a check. If it throws an unexpected exception, the check fails and the run goes on. */
  private suspend fun guarded(run: suspend () -> CheckResult): CheckResult {
    val started = TimeSource.Monotonic.markNow()
    return try {
      run()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      CheckResult.Failed(
          "The check threw ${e::class.simpleName} after ${started.elapsedNow()}: ${e.message}", e)
    }
  }
}
