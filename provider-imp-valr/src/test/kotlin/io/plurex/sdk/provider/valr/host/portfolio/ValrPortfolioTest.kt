package io.plurex.sdk.provider.valr.host.portfolio

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualByComparingTo
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketPosition
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.provider.valr.FakeValrClient
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.client.ValrAccount
import io.plurex.sdk.provider.valr.client.ValrAccountLeverageInformation
import io.plurex.sdk.provider.valr.client.ValrAccountMarginStatus
import io.plurex.sdk.provider.valr.client.ValrCurrencyPairTypes
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import io.plurex.sdk.provider.valr.client.ValrPositionSide
import io.plurex.sdk.provider.valr.inTurn
import io.plurex.sdk.provider.valr.marginInformationFixture
import io.plurex.sdk.provider.valr.valrPairFixture
import io.plurex.sdk.provider.valr.valrPositionFixture
import io.plurex.sdk.provider.valr.warmMarkets
import io.plurex.sdk.provider.valr.withMarkets
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrPortfolioTest {
  private val account = Credential.ApiKey(VALR_ID, "key", "secret")
  private val perp = Instrument.Perp("BTC", "USDT")
  private val spot = Instrument.Spot("BTC", "USDT")

  private val client = FakeValrClient().apply { withMarkets() }
  /** Created on first use, with the markets that the test has set by then. */
  private val testObj by lazy { ValrPortfolio(client, warmMarkets(client)) }

  private fun bd(value: String) = BigDecimal(value)

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  private fun balance(currency: String, available: String, total: String) =
      ValrAccount(
          currency = currency,
          available = bd(available),
          reserved = bd(total) - bd(available),
          total = bd(total))

  @Test
  fun `a wallet for each currency the account holds, and none for one it holds nothing of`() {
    client.balances = {
      listOf(balance("BTC", "0.5", "1.5"), balance("USDT", "100", "100"), balance("ETH", "0", "0"))
    }

    val actual = runBlocking { testObj.wallets(account) }

    assertThat(actual.map { it.asset }).containsExactly("BTC", "USDT")
    assertThat(actual[0].total).isEqualTo(bd("1.5"))
    assertThat(actual[0].available).isEqualTo(bd("0.5"))
    assertThat(actual.map { it.id }).containsExactly("BTC", "USDT")
    assertThat(actual[0].group).isNull()
  }

  @Test
  fun `an open position is one side, with VALR's entry price, the mark and its own ID`() {
    client.positions = { listOf(valrPositionFixture()) }
    client.summaries = listOf(ValrMarketSummary("BTCUSDTPERP", markPrice = bd("51000")))

    val actual = runBlocking { testObj.openPositions(account) }.single()

    assertThat(actual.instrument).isEqualTo(perp)
    assertThat(actual.mode).isEqualTo(PositionMode.NETTING)
    assertThat(actual.shortSide).isNull()
    val long = actual.longSide!!
    assertThat(long.size).isEqualTo(bd("1.5"))
    assertThat(long.entryPrice).isEqualTo(bd("50000"))
    assertThat(long.markPrice).isEqualTo(bd("51000"))
    assertThat(long.unrealizedPnl).isEqualTo(AssetValue("USDT", bd("1500")))
    assertThat(long.id).isEqualTo("position-1")
    // VALR reports no liquidation price.
    assertThat(long.liquidationPrice).isNull()
  }

  @Test
  fun `a short is the short side, and what VALR does not report is absent and not zero`() {
    client.positions = {
      listOf(valrPositionFixture(side = ValrPositionSide.sell, averageEntryPrice = "0"))
    }

    val actual = runBlocking { testObj.openPositions(account) }.single()

    assertThat(actual.longSide).isNull()
    val short = actual.shortSide!!
    assertThat(short.size).isEqualTo(bd("1.5"))
    assertThat(short.entryPrice).isNull()
    assertThat(short.markPrice).isNull()
  }

  @Test
  fun `a position with no size is no open position, and no account asks for no marks`() {
    client.positions = { listOf(valrPositionFixture(quantity = "0")) }
    assertThat(runBlocking { testObj.openPositions(account) }).isEmpty()

    client.calls.clear()
    client.positions = { emptyList() }
    assertThat(runBlocking { testObj.openPositions(account) }).isEmpty()
    assertThat(client.calls).containsExactly("openFuturesPositions")
  }

  @Test
  fun `positions resolve a pair missing from the cache by refreshing and never guess one`() {
    val listed = Instrument.Perp("ETH", "USDT")
    val position = valrPositionFixture(pair = "ETHUSDTPERP", side = ValrPositionSide.sell)
    client.positions = inTurn(listOf(position), listOf(position.copy(pair = "NEWUSDTPERP")))
    client.symbols = emptyMap()
    client.refreshedSymbols = mapOf("ETHUSDTPERP" to listed)

    assertThat(runBlocking { testObj.openPositions(account) }.single().instrument).isEqualTo(listed)
    assertThat(codeOf { testObj.openPositions(account) }).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `a perpetual's state has its position, the account's collateral and its leverage`() {
    client.positions = {
      listOf(valrPositionFixture(), valrPositionFixture(pair = "ETHUSDTPERP", quantity = "9"))
    }
    client.marginInformation = {
      marginInformationFixture(available = "1000", collateralized = "5000", unrealised = "-500")
    }
    client.leverage = { ValrAccountLeverageInformation(10.0) }
    client.summaries = listOf(ValrMarketSummary("BTCUSDTPERP", markPrice = bd("51000")))

    val actual = runBlocking { testObj.marketState(account, perp) } as MarketState.Derivative

    assertThat(actual.instrument).isEqualTo(perp)
    assertThat(actual.position.longSide!!.size).isEqualTo(bd("1.5"))
    assertThat(actual.position.longSide!!.markPrice).isEqualTo(bd("51000"))
    assertThat(actual.position.shortSide).isNull()
    assertThat(actual.collateral.valueAsset).isEqualTo("USDC")
    // VALR does not say which currencies count.
    assertThat(actual.collateral.walletIds).isEmpty()
    assertThat(actual.collateral.total)
        .isEqualTo(runBlocking { testObj.marginStates(account) }.single().collateralValue)
    assertThat(actual.collateral.total).isEqualByComparingTo(bd("5500"))
    assertThat(actual.collateral.available).isEqualByComparingTo(bd("1000"))
    assertThat(actual.leverageSetting).isEqualTo(MarketLeverageSetting.Enabled(bd("10.0")))
  }

  @Test
  fun `a perpetual with no position has an empty one, and its mark is not asked for`() {
    val actual = runBlocking { testObj.marketState(account, perp) } as MarketState.Derivative

    assertThat(actual.position)
        .isEqualTo(MarketPosition(instrument = perp, mode = PositionMode.NETTING))
    assertThat(client.calls.contains("marketSummary")).isEqualTo(false)
  }

  @Test
  fun `a perp on an account with futures off reports leverage as disabled`() {
    client.marginStatus = { ValrAccountMarginStatus(marginEnabled = false, futuresEnabled = false) }

    val actual = runBlocking { testObj.marketState(account, perp) } as MarketState.Derivative

    assertThat(actual.leverageSetting).isEqualTo(MarketLeverageSetting.Disabled)
    assertThat(client.calls.contains("accountLeverageInformation")).isEqualTo(false)
  }

  @Test
  fun `a perpetual with no leverage to set reports none, as its market says`() {
    client.pairs =
        listOf(valrPairFixture("BTCUSDTPERP", "BTC", "USDT", type = ValrCurrencyPairTypes.FUTURE))

    val actual = runBlocking { testObj.marketState(account, perp) } as MarketState.Derivative

    assertThat(actual.leverageSetting).isNull()
  }

  @Test
  fun `spot margin pairs are presented as plain spot`() {
    client.pairs = listOf(valrPairFixture("BTCUSDT", "BTC", "USDT", initialMarginFraction = 0.2))
    client.balances = { listOf(balance("BTC", "1.0", "1.0"), balance("USDT", "100.0", "150.0")) }

    val actual = runBlocking { testObj.marketState(account, spot) } as MarketState.Spot

    assertThat(actual.base.available).isEqualTo(bd("1.0"))
    assertThat(actual.quote.available).isEqualTo(bd("100.0"))
    assertThat(client.calls).containsExactly("myBalances")
  }

  @Test
  fun `a spot market the account holds nothing in has balances of zero`() {
    val actual = runBlocking { testObj.marketState(account, spot) } as MarketState.Spot

    assertThat(actual.base.available).isEqualTo(BigDecimal.ZERO)
    assertThat(actual.quote.available).isEqualTo(BigDecimal.ZERO)
    // An empty wallet is still named.
    assertThat(listOf(actual.base.walletId, actual.quote.walletId)).containsExactly("BTC", "USDT")
  }

  @Test
  fun `a market of a kind VALR has none of has no state`() {
    assertThat(codeOf { testObj.marketState(account, Instrument.PerpInv("BTC", "USD")) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `a flat margin account is one row from the live v2 status`() {
    val state = runBlocking { testObj.marginStates(account) }.single()

    assertThat(state.marginGroupId).isEqualTo("account")
    assertThat(state.valueAsset).isEqualTo("USDC")
    assertThat(state.collateralValue).isEqualByComparingTo(bd("190.204376441963171875"))
    assertThat(state.initialMargin).isEqualByComparingTo(bd("0"))
    assertThat(state.maintenanceMargin).isNull()
    assertThat(state.maintenanceMarginUsage).isEqualTo(BigDecimal.ZERO)
  }

  @Test
  fun `an open account sums its equity and counts open orders as margin in use`() {
    client.marginInformation = {
      marginInformationFixture(
          available = "1000",
          tradeReserved = "10",
          collateralized = "200",
          unrealised = "-50",
          borrowed = "100",
          initialRequired = "150",
          exposure = "2120",
          marginFraction = "0.25")
    }

    val state = runBlocking { testObj.marginStates(account) }.single()

    assertThat(state.collateralValue).isEqualByComparingTo(bd("1060"))
    assertThat(state.initialMargin).isEqualByComparingTo(bd("160"))
    assertThat(state.maintenanceMargin).isNull()
    assertThat(state.maintenanceMarginUsage).isNotNull().isEqualByComparingTo(bd("0.12"))
  }

  @Test
  fun `maintenance usage reaches 1 where VALR auto-closes, not at its maintenance fraction`() {
    client.marginInformation = {
      marginInformationFixture(exposure = "2120", marginFraction = "0.04")
    }
    assertThat(runBlocking { testObj.marginStates(account) }.single().maintenanceMarginUsage)
        .isNotNull()
        .isEqualByComparingTo(bd("0.75"))

    client.marginInformation = {
      marginInformationFixture(exposure = "2120", marginFraction = "0.03")
    }
    assertThat(runBlocking { testObj.marginStates(account) }.single().maintenanceMarginUsage)
        .isEqualTo(BigDecimal.ONE)
  }

  @Test
  fun `maintenance usage is not reported when something is open and VALR gives no fraction`() {
    listOf(
            marginInformationFixture(exposure = "2120"),
            marginInformationFixture(positionsAtEntry = "2000"),
            marginInformationFixture(borrowed = "100"),
            marginInformationFixture(tradeReserved = "10"),
        )
        .forEach { information ->
          client.marginInformation = { information }

          assertThat(runBlocking { testObj.marginStates(account) }.single().maintenanceMarginUsage)
              .isNull()
        }
  }

  @Test
  fun `an account with margin and futures both off has no margin group`() {
    client.marginStatus = { ValrAccountMarginStatus(marginEnabled = false, futuresEnabled = false) }

    assertThat(runBlocking { testObj.marginStates(account) }).isEmpty()
    assertThat(client.calls).containsExactly("accountMarginStatus")
  }

  @Test
  fun `either flag on gives the account its row`() {
    listOf(
            ValrAccountMarginStatus(marginEnabled = true, futuresEnabled = false),
            ValrAccountMarginStatus(marginEnabled = false, futuresEnabled = true),
        )
        .forEach { status ->
          client.marginStatus = { status }

          assertThat(runBlocking { testObj.marginStates(account) }).hasSize(1)
        }
  }
}
