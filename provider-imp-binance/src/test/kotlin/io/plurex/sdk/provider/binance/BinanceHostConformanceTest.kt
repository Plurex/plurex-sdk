package io.plurex.sdk.provider.binance

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.CheckResult
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.ConformanceReport
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSend
import io.plurex.sdk.provider.binance.live.BinanceTopOfBook
import java.math.BigDecimal
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Runs the host conformance suite on the Binance host, with an in-memory Binance. Every response
 * and stream message is checked against the contract's rules. One run covers spot, USDⓈ-M and
 * COIN-M for the same account.
 */
class BinanceHostConformanceTest {
  private val market = FakeBinanceMarketData()
  private val binance = FakeBinanceExchange(market, ACCOUNT)
  private val host =
      ContractCheckingExecutionHost(BinanceExecutionHost(binance, warmMarkets(market)))

  private lateinit var heldBefore: List<Map<String, BigDecimal>>

  /**
   * Runs the whole suite on an account that holds USDT and BTC on spot, USDT on USDⓈ-M and BTC on
   * COIN-M. The account also traded on each of them a month ago, so the transaction listing has to
   * go back that far.
   */
  private fun assess(allowOrdersToTrade: Boolean): ConformanceReport {
    val aMonthAgo = System.currentTimeMillis() - 30.days.inWholeMilliseconds
    binance.now = { aMonthAgo }
    binance.spot.coins += mapOf("USDT" to BigDecimal(200), "BTC" to BigDecimal("0.01"))
    binance.usdm.transfer("USDT", BigDecimal(100))
    binance.coinm.transfer("BTC", BigDecimal("0.01"))
    return runBlocking {
      tradedThen(BinanceProduct.spot, "BTCUSDT", "0.001")
      tradedThen(BinanceProduct.usdm, "BTCUSDT", "0.002")
      tradedThen(BinanceProduct.coinm, "BTCUSD_PERP", "1")
      binance.now = System::currentTimeMillis
      heldBefore = held()
      // The markets move each time an order is read, so that a trigger at the best price is
      // reached.
      binance.onAsked = { asked ->
        if (asked.method == "GET" && asked.path in setOf("v1/algoOrder", "v3/order")) binance.tick()
      }
      val report =
          Conformance.assess(
              host = host,
              credential = ACCOUNT,
              topOfBook = BinanceTopOfBook(warmVenue(market)),
              config =
                  ConformanceConfig(
                      allowOrdersToTrade = allowOrdersToTrade,
                      badCredential = Credential.ApiKey(BINANCE_ID, "X".repeat(64), "x".repeat(64)),
                      missingOrderId = "BTC-USDT-SPOT::1",
                      patience = 300.milliseconds,
                      streamPatience = 300.milliseconds,
                  ),
          )

      assertThat(report.failed.map { it.check.name }, report.format()).isEmpty()
      assertThat(report.fixtures.filter { it.failed }, report.format()).isEmpty()
      assertThat(report.conforms, report.format()).isEqualTo(allowOrdersToTrade)
      assertThat(report.records.map { it.check.scope }.toSet())
          .isEqualTo(CheckScope.entries.toSet())
      assertThat(
              binance.asked
                  .filter { it.path == "v1/income" }
                  .groupBy { it.product }
                  .map { (_, reads) ->
                    reads.minOf { it.parameters.getValue("startTime").toLong() } <= aMonthAgo
                  })
          .isEqualTo(listOf(true, true))
      // No order is left open, no balance is locked, every setting is restored, and no stream is
      // left open.
      assertThat((listOf(binance.spot) + binance.futures).flatMap { it.orders }.filter { it.open })
          .isEmpty()
      assertThat(binance.futures.flatMap { it.algoOrders }.filter { it.waits }).isEmpty()
      assertThat(binance.futures.map { it.algoOrders.isNotEmpty() })
          .containsExactlyInAnyOrder(true, true)
      assertThat(binance.futures.map { it.flat() }).containsExactlyInAnyOrder(true, true)
      assertThat(binance.hedged).isEqualTo(false)
      assertThat(binance.futures.flatMap { it.leverages.values }.toSet()).isEqualTo(setOf(20))
      assertThat(binance.streams()).isEqualTo(0)
      report
    }
  }

  private suspend fun tradedThen(product: BinanceProduct, symbol: String, quantity: String) {
    val version = if (product == BinanceProduct.spot) "v3" else "v1"
    for (side in listOf("BUY", "SELL")) binance.signedSend(
        BinanceSend.POST,
        ACCOUNT,
        product,
        listOf(version, "order"),
        listOf("symbol" to symbol, "side" to side, "type" to "MARKET", "quantity" to quantity))
  }

  private fun ConformanceReport.skips(): Map<String, String> =
      skipped.associate { it.check.name to (it.result as CheckResult.Skipped).reason }

  /** What the account holds: the spot balances, and the wallets of each futures account. */
  private fun held(): List<Map<String, BigDecimal>> =
      listOf(binance.spot.coins.toMap()) + binance.futures.map { it.wallets.toMap() }

  /**
   * The checks that every run skips, because the market or the host does not declare the feature,
   * or has nothing to check.
   */
  private val alwaysSkipped =
      mapOf(
          "The leverage of $spot is read and set" to
              "Neither the host nor $spot declares that its leverage can be read",
          "A leverage $spot does not accept is refused" to
              "Neither the host nor $spot declares that its leverage can be set",
          "The position mode of $spot is read and set" to
              "Neither the host nor $spot declares that its position mode can be read",
          "A position mode $spot does not offer is refused" to
              "Neither the host nor $spot declares that its position mode can be set",
          "A limit order to open a long and one to open a short both rest in a hedged $spot" to
              "$spot does not declare a position effect on limit orders",
          "A value below the minimum value is refused in $inverse" to
              "$inverse does not publish a minimum value",
          "Several orders are cancelled by client order ID in $spot" to
              "The host does not declare cancelling several orders by client order ID",
          "The histories reach back to an order older than a week" to
              "The host does not declare a listing of every closed order",
          "The transaction stream opens" to NO_TRANSACTION_STREAM,
          "The transaction stream reported the postings of the run" to NO_TRANSACTION_STREAM,
      ) +
          listOf(perp, inverse).flatMap {
            listOf(
                "A position mode $it does not offer is refused" to
                    "$it offers every position mode, so there is none to refuse",
                "An order option $it does not declare is refused" to
                    "$it declares every option of a limit order, so there is none to refuse")
          } +
          listOf(spot, perp, inverse).map {
            "A size below the minimum size is refused in $it" to
                "The minimum size of $it is its size increment, so no size is below it"
          }

  @Test
  fun `the host passes the conformance suite with every order resting, and leaves the account as it was`() {
    val report = assess(allowOrdersToTrade = false)

    // Apart from the checks that are always skipped, each market skips the ten that let an order
    // trade.
    assertThat(report.skips(), name = report.format())
        .isEqualTo(
            alwaysSkipped +
                listOf(spot, perp, inverse).flatMap {
                  listOf(
                      "A market order trades and is traded back in $it" to TRADING_OFF,
                      "A limit order priced to trade fills in $it" to TRADING_OFF,
                      "A fill or kill order trades its whole size in $it" to TRADING_OFF,
                      "A market order $it does not declare is refused" to TRADING_OFF,
                      "A post only order that would trade is refused in $it" to TRADING_OFF,
                      "A hedged $it holds a long and a short at once" to TRADING_OFF,
                      "A trigger market order rests and is cancelled in $it" to TRADING_OFF,
                      "A trigger market order fires and trades in $it" to TRADING_OFF,
                      "A trigger limit order fires and trades in $it" to TRADING_OFF,
                      "The fills of the orders that traded in $it are listed" to TRADING_OFF)
                })
    assertThat(report.skipped.size to report.records.count { it.passed }).isEqualTo(47 to 75)
    assertThat(held()).isEqualTo(heldBefore)
  }

  @Test
  fun `the host passes the conformance suite with orders that trade, and leaves the account flat`() {
    val report = assess(allowOrdersToTrade = true)

    assertThat(report.skips(), name = report.format())
        .isEqualTo(
            alwaysSkipped +
                ("A hedged $spot holds a long and a short at once" to "$spot has no positions"))
    assertThat(report.skipped.size to report.records.count { it.passed }).isEqualTo(18 to 104)
    // Orders traded on each API and were traded back. The account therefore holds what it held
    // before, less the fees and the spread, and never more of any asset.
    for ((before, after) in heldBefore.zip(held())) {
      assertThat(after == before).isEqualTo(false)
      for ((asset, amount) in before) assertThat(after.getValue(asset) <= amount, asset).isTrue()
    }
  }

  private companion object {
    val spot = Instrument.Spot("BTC", "USDT")
    val perp = Instrument.Perp("BTC", "USDT")
    val inverse = Instrument.PerpInv("BTC", "USD")

    const val TRADING_OFF =
        "The run is not allowed to let an order trade (config.allowOrdersToTrade is off)"
    const val NO_TRANSACTION_STREAM =
        "The host does not declare a transaction stream (supportsSubscribeToTransactions)"
  }
}
