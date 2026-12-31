package io.plurex.sdk.provider.bybit.host.settings

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.BybitExecutionHost
import io.plurex.sdk.provider.bybit.FakeBook
import io.plurex.sdk.provider.bybit.FakeBybitV5Client
import io.plurex.sdk.provider.bybit.accountInfoFixture
import io.plurex.sdk.provider.bybit.bybitV5PositionFixture
import io.plurex.sdk.provider.bybit.client.BybitLeverageSet
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.PositionModeSet
import io.plurex.sdk.provider.bybit.client.bybitRetCodeError
import io.plurex.sdk.provider.bybit.warmMarkets
import io.plurex.sdk.provider.bybit.withMarkets
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class BybitSettingsTest {
  private val account = Credential.ApiKey(BYBIT_ID, "key", "secret")
  private val btcSpot = Instrument.Spot("BTC", "USDT")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val btcUsdcPerp = Instrument.Perp("BTC", "USDC")
  private val btcPerpInv = Instrument.PerpInv("BTC", "USD")

  /** The positions requested, as category and symbol. */
  private val asked = mutableListOf<Pair<BybitProductType, String?>>()

  /** A cross margin account. Every market has a one-way position with 10 times leverage. */
  private val client =
      FakeBybitV5Client().apply {
        withMarkets()
        accountInfo = { accountInfoFixture("REGULAR_MARGIN") }
        positions = { category, symbol, _ ->
          asked += category to symbol
          listOf(bybitV5PositionFixture().copy(positionIdx = 0, leverage = bd("10")))
        }
      }

  /**
   * The host whose settings are tested. It checks each call against its capabilities and its
   * markets.
   */
  private val testObj = BybitExecutionHost(client, warmMarkets(client))

  private fun bd(value: String) = BigDecimal(value)

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @Test
  fun `leverage is what the market's position carries, read in the market's own category`() {
    val actual = runBlocking { testObj.getMarketLeverage(account, btcPerp) }

    assertThat(actual).isEqualTo(MarketLeverageSetting.Enabled(bd("10")))
    assertThat(asked).containsExactly(BybitProductType.linear to "BTCUSDT")
  }

  @Test
  fun `inverse leverage uses the inverse category`() {
    client.positions = { category, symbol, _ ->
      asked += category to symbol
      listOf(bybitV5PositionFixture().copy(leverage = bd("5")))
    }

    val actual = runBlocking { testObj.getMarketLeverage(account, btcPerpInv) }

    assertThat(actual).isEqualTo(MarketLeverageSetting.Enabled(bd("5")))
    assertThat(asked).containsExactly(BybitProductType.inverse to "BTCUSD")
  }

  @Test
  fun `a portfolio margined account's leverage is disabled, as its market state says`() {
    client.accountInfo = { accountInfoFixture("PORTFOLIO_MARGIN") }

    assertThat(runBlocking { testObj.getMarketLeverage(account, btcPerp) })
        .isEqualTo(MarketLeverageSetting.Disabled)
  }

  @Test
  fun `leverage Bybit does not report is unknown`() {
    client.positions = inTurnOf(emptyList(), listOf(bybitV5PositionFixture().copy(leverage = null)))

    assertThat(runBlocking { testObj.getMarketLeverage(account, btcPerp) })
        .isEqualTo(MarketLeverageSetting.Unknown())
    assertThat(runBlocking { testObj.getMarketLeverage(account, btcPerp) })
        .isEqualTo(MarketLeverageSetting.Unknown())
  }

  @Test
  fun `the position mode is hedging when Bybit holds the position by side, and netting otherwise`() {
    client.positions =
        inTurnOf(
            listOf(bybitV5PositionFixture().copy(positionIdx = 1)),
            listOf(bybitV5PositionFixture().copy(positionIdx = 2)),
            listOf(bybitV5PositionFixture().copy(positionIdx = 0)))

    val modes = runBlocking { List(3) { testObj.getMarketPositionMode(account, btcPerp) } }

    assertThat(modes)
        .containsExactly(PositionMode.HEDGING, PositionMode.HEDGING, PositionMode.NETTING)
  }

  @Test
  fun `a market Bybit lists no position for has its one mode, and is not known where it has two`() {
    client.positions = { _, _, _ -> emptyList() }

    // The USDC perpetual and the inverse perpetual support only one-way positions.
    for (oneWay in listOf(btcUsdcPerp, btcPerpInv)) {
      assertThat(runBlocking { testObj.getMarketPositionMode(account, oneWay) })
          .isEqualTo(PositionMode.NETTING)
    }
    // The USDT perpetual can be one-way or hedged, and Bybit did not report which.
    assertThat(codeOf { testObj.getMarketPositionMode(account, btcPerp) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `leverage is set on both sides of the market, and the answer is what Bybit accepted`() {
    val linear = runBlocking { testObj.setMarketLeverage(account, btcUsdcPerp, bd("2.50")) }
    val inverse = runBlocking { testObj.setMarketLeverage(account, btcPerpInv, bd("100")) }

    assertThat(linear).isEqualTo(MarketLeverageSetting.Enabled(bd("2.50")))
    assertThat(inverse).isEqualTo(MarketLeverageSetting.Enabled(bd("100")))
    assertThat(client.leverageSets)
        .containsExactly(
            BybitLeverageSet(BybitProductType.linear, "BTCPERP", "2.50", "2.50"),
            BybitLeverageSet(BybitProductType.inverse, "BTCUSD", "100", "100"))
  }

  @Test
  fun `leverage outside the market's least, most or step is refused before Bybit is called`() {
    for (leverage in listOf("0.5", "100.01", "2.005", "0", "-1")) {
      assertThat(
              codeOf { testObj.setMarketLeverage(account, btcPerp, bd(leverage)) }, name = leverage)
          .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    }
    assertThat(client.leverageSets).isEmpty()
  }

  @Test
  fun `the position mode is set in Bybit's own numbers, and the answer is what Bybit accepted`() {
    val hedging = runBlocking {
      testObj.setMarketPositionMode(account, btcPerp, PositionMode.HEDGING)
    }
    val netting = runBlocking {
      testObj.setMarketPositionMode(account, btcPerp, PositionMode.NETTING)
    }

    assertThat(hedging).isEqualTo(PositionMode.HEDGING)
    assertThat(netting).isEqualTo(PositionMode.NETTING)
    assertThat(client.positionModeSets)
        .containsExactly(
            PositionModeSet(BybitProductType.linear, symbol = "BTCUSDT", mode = 3),
            PositionModeSet(BybitProductType.linear, symbol = "BTCUSDT", mode = 0))
  }

  @Test
  fun `only a USDT perpetual's position mode can be set`() {
    for (market in listOf(btcUsdcPerp, btcPerpInv, btcSpot)) {
      for (mode in PositionMode.entries) {
        assertThat(
                codeOf { testObj.setMarketPositionMode(account, market, mode) },
                name = "$market $mode")
            .isEqualTo(ErrorCodes.NOT_SUPPORTED)
      }
    }
    assertThat(client.positionModeSets).isEmpty()
  }

  @Test
  fun `a spot market has no setting, and a market Bybit does not list is not found`() {
    val unlisted = Instrument.Perp("SOL", "USDT")
    fun calls(market: Instrument) =
        listOf<suspend () -> Any?>(
            { testObj.getMarketLeverage(account, market) },
            { testObj.setMarketLeverage(account, market, bd("2")) },
            { testObj.getMarketPositionMode(account, market) },
            { testObj.setMarketPositionMode(account, market, PositionMode.NETTING) },
        )

    for (call in calls(btcSpot)) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    for (call in calls(unlisted)) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `a leverage set while it is off for the account is rejected, with Bybit's own code`() {
    client.before = { call, _ ->
      if (call == "setLeverage")
          throw bybitRetCodeError(110038, "Portfolio margin mode does not support set leverage")!!
    }

    val refused =
        runCatching { runBlocking { testObj.setMarketLeverage(account, btcPerp, bd("10")) } }
            .exceptionOrNull() as ExecutionHostException

    assertThat(refused.error.code).isEqualTo(ErrorCodes.REJECTED)
    assertThat(refused.error.nativeCode).isEqualTo("110038")
    assertThat(refused.error.nativeDescription)
        .isEqualTo("Portfolio margin mode does not support set leverage")
  }

  @Test
  fun `a setting that is the one asked for already is set`() {
    client.trading(FakeBook(bd("60000"), bd("60001")), mapOf("USDT" to "100"))

    // The contracts start as one-way with 10 times leverage. Bybit answers each of these calls with
    // "not modified", which the client treats as success.
    assertThat(runBlocking { testObj.setMarketLeverage(account, btcPerp, bd("10")) })
        .isEqualTo(MarketLeverageSetting.Enabled(bd("10")))
    assertThat(
            runBlocking { testObj.setMarketPositionMode(account, btcPerp, PositionMode.NETTING) })
        .isEqualTo(PositionMode.NETTING)
    assertThat(runBlocking { testObj.getMarketLeverage(account, btcPerp) })
        .isEqualTo(MarketLeverageSetting.Enabled(bd("10")))
  }

  @Test
  fun `a kind of instrument Bybit's host has none of has no setting to read or to set`() {
    val future = Instrument.Future("BTC", "USDT", java.time.LocalDate.of(2026, 12, 25))
    val calls =
        listOf<suspend () -> Any?>(
            { testObj.getMarketLeverage(account, future) },
            { testObj.setMarketLeverage(account, future, bd("2")) },
            { testObj.getMarketPositionMode(account, future) },
            { testObj.setMarketPositionMode(account, future, PositionMode.NETTING) },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.calls).isEmpty()
  }

  /** Returns each of [answers] in turn, for any request. */
  private fun <T> inTurnOf(vararg answers: T): (BybitProductType, String?, String?) -> T {
    var next = 0
    return { _, _, _ -> answers[minOf(next++, answers.lastIndex)] }
  }
}
