package io.plurex.sdk.provider.bybit.host.portfolio

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketCollateral
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketPosition
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.FakeBybitV5Client
import io.plurex.sdk.provider.bybit.accountInfoFixture
import io.plurex.sdk.provider.bybit.bybitV5PositionFixture
import io.plurex.sdk.provider.bybit.bybitV5WalletBalanceFixture
import io.plurex.sdk.provider.bybit.bybitV5WalletCoinBalanceFixture
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitSideV5
import io.plurex.sdk.provider.bybit.client.BybitV5Position
import io.plurex.sdk.provider.bybit.client.BybitV5WalletBalance
import io.plurex.sdk.provider.bybit.client.BybitV5WalletCoinBalance
import io.plurex.sdk.provider.bybit.inTurn
import io.plurex.sdk.provider.bybit.unifiedWalletFixture
import io.plurex.sdk.provider.bybit.walletCoinJson
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class BybitPortfolioTest {

  private val arbitraryCredentials = Credential.ApiKey(BYBIT_ID, "key", "secret")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val client = FakeBybitV5Client()
  private val testObj = BybitPortfolio(client)

  private fun bd(value: Int) = BigDecimal(value)

  private fun bd(value: String) = BigDecimal(value)

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  /** A one-way position with a size, on the given side. */
  private fun open(symbol: String, side: BybitSideV5 = BybitSideV5.Buy): BybitV5Position =
      bybitV5PositionFixture().copy(symbol = symbol, positionIdx = 0, side = side, size = bd(1))

  @Test
  fun `wallets are one for each coin, summed across what Bybit lists`() {
    val btc =
        bybitV5WalletCoinBalanceFixture()
            .copy(coin = "BTC", walletBalance = bd(2), locked = bd(0), availableToWithdraw = bd(0))
    val usdt =
        bybitV5WalletCoinBalanceFixture()
            .copy(
                coin = "USDT",
                walletBalance = bd(100),
                locked = bd(10),
                availableToWithdraw = bd(50))
    client.walletBalances = {
      listOf(
          bybitV5WalletBalanceFixture().copy(coin = listOf(btc, usdt)),
          bybitV5WalletBalanceFixture().copy(coin = listOf(btc)))
    }

    val actual = runBlocking { testObj.wallets(arbitraryCredentials) }

    assertThat(actual)
        .containsExactly(
            Wallet(id = "BTC", asset = "BTC", total = bd(4), available = bd(4)),
            Wallet(id = "USDT", asset = "USDT", total = bd(100), available = bd(50)))
  }

  @Test
  fun `an account with no unified wallet has no wallets`() {
    assertThat(runBlocking { testObj.wallets(arbitraryCredentials) }).isEmpty()
  }

  @Test
  fun getOpenPositions() {
    val linear = Instrument.Perp("BTC", "USDT")
    val linearUsdc = Instrument.Perp("SOL", "USDC")
    val inverse = Instrument.PerpInv("ETH", "USD")
    client.positions = { category, symbol, settleCoin ->
      check(symbol == null)
      when (category to settleCoin) {
        BybitProductType.linear to "USDT" -> listOf(open("BTCUSDT"))
        BybitProductType.linear to "USDC" -> listOf(open("SOLPERP"))
        BybitProductType.inverse to null -> listOf(open("ETHUSD", BybitSideV5.Sell))
        else -> error("No positions are read for $category settled in $settleCoin")
      }
    }
    client.symbols =
        mapOf(
            BybitProductType.linear to mapOf("BTCUSDT" to linear, "SOLPERP" to linearUsdc),
            BybitProductType.inverse to mapOf("ETHUSD" to inverse))

    val actual = runBlocking { testObj.openPositions(arbitraryCredentials) }

    assertThat(actual.map { it.instrument }).isEqualTo(listOf(linear, linearUsdc, inverse))
    assertThat(actual.map { it.longSide?.size }).isEqualTo(listOf(bd(1), bd(1), null))
    assertThat(actual.map { it.shortSide?.size }).isEqualTo(listOf(null, null, bd(1)))
    assertThat(actual.map { it.mode }.distinct()).containsExactly(PositionMode.NETTING)
  }

  @Test
  fun `a position side has the prices and PnL Bybit reports, and no ID`() {
    client.positions = { category, _, settleCoin ->
      when (category to settleCoin) {
        BybitProductType.linear to "USDT" ->
            listOf(
                open("BTCUSDT")
                    .copy(
                        avgPrice = bd(60000),
                        markPrice = bd(61000),
                        unrealisedPnl = bd(1000),
                        liqPrice = bd(37688)))
        BybitProductType.inverse to null ->
            listOf(open("BTCUSD", BybitSideV5.Sell).copy(unrealisedPnl = bd("0.01")))
        else -> emptyList()
      }
    }
    client.symbols =
        mapOf(
            BybitProductType.linear to mapOf("BTCUSDT" to btcPerp),
            BybitProductType.inverse to mapOf("BTCUSD" to Instrument.PerpInv("BTC", "USD")))

    val (linear, inverse) = runBlocking { testObj.openPositions(arbitraryCredentials) }

    val long = linear.longSide!!
    assertThat(long.entryPrice).isEqualTo(bd(60000))
    assertThat(long.markPrice).isEqualTo(bd(61000))
    assertThat(long.unrealizedPnl).isEqualTo(AssetValue("USDT", bd(1000)))
    assertThat(long.liquidationPrice).isEqualTo(bd(37688))
    assertThat(long.id).isNull()
    // An inverse contract settles in its base coin, so its PnL is also in that coin.
    assertThat(inverse.shortSide!!.unrealizedPnl).isEqualTo(AssetValue("BTC", bd("0.01")))
  }

  @Test
  fun `a position side Bybit reports no entry price for has none, and never a price of zero`() {
    val unpriced = inTurn<BigDecimal?>(null, bd(0))
    client.positions = { category, _, settleCoin ->
      if (category == BybitProductType.linear && settleCoin == "USDT")
          listOf(open("BTCUSDT").copy(avgPrice = unpriced()))
      else emptyList()
    }
    client.symbols = mapOf(BybitProductType.linear to mapOf("BTCUSDT" to btcPerp))

    repeat(2) {
      val position = runBlocking { testObj.openPositions(arbitraryCredentials) }.single()

      assertThat(position.longSide!!.size).isEqualTo(bd(1))
      assertThat(position.longSide!!.entryPrice).isNull()
    }
  }

  @Test
  fun `a market whose position has no size on either side is not an open position`() {
    client.positions = { category, _, settleCoin ->
      if (category == BybitProductType.linear && settleCoin == "USDT")
          listOf(
              open("BTCUSDT").copy(positionIdx = 1, side = null, size = bd(0)),
              open("BTCUSDT").copy(positionIdx = 2, side = null, size = bd(0)),
              open("ETHUSDT").copy(positionIdx = 0, side = null, size = bd(0)),
              open("SOLUSDT").copy(positionIdx = 2, side = BybitSideV5.Sell))
      else emptyList()
    }
    client.symbols =
        mapOf(
            BybitProductType.linear to
                mapOf(
                    "BTCUSDT" to btcPerp,
                    "ETHUSDT" to Instrument.Perp("ETH", "USDT"),
                    "SOLUSDT" to Instrument.Perp("SOL", "USDT")))

    val actual = runBlocking { testObj.openPositions(arbitraryCredentials) }.single()

    assertThat(actual.instrument).isEqualTo(Instrument.Perp("SOL", "USDT"))
    assertThat(actual.longSide).isNull()
    assertThat(actual.shortSide!!.size).isEqualTo(bd(1))
    assertThat(actual.mode).isEqualTo(PositionMode.HEDGING)
  }

  @Test
  fun `positions resolve a symbol missing from the cache by refreshing and never guess one`() {
    val listed = Instrument.Perp("SOL", "USDT")
    val linearUsdt = inTurn(listOf(open("SOLUSDT")), listOf(open("NEWUSDT")))
    client.positions = { category, _, settleCoin ->
      if (category == BybitProductType.linear && settleCoin == "USDT") linearUsdt() else emptyList()
    }
    client.symbols = emptyMap()
    client.refreshedSymbols = mapOf(BybitProductType.linear to mapOf("SOLUSDT" to listed))

    assertThat(runBlocking { testObj.openPositions(arbitraryCredentials) }.single().instrument)
        .isEqualTo(listed)
    assertThat(codeOf { testObj.openPositions(arbitraryCredentials) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(client.refreshes).containsExactly(BybitProductType.linear, BybitProductType.linear)
  }

  @Test
  fun `getMarketState queries inverse positions for inverse perpetual`() {
    val instrument = Instrument.PerpInv("ETH", "USD")
    stubMarginMode("REGULAR_MARGIN")
    client.positions = { category, symbol, _ ->
      check(category == BybitProductType.inverse && symbol == "ETHUSD")
      listOf(
          bybitV5PositionFixture()
              .copy(
                  positionIdx = 0,
                  symbol = "ETHUSD",
                  side = BybitSideV5.Buy,
                  size = bd(2),
                  avgPrice = bd(3000)))
    }
    stubWallet(unifiedWalletFixture(totalMarginBalance = "1000", totalAvailableBalance = "800"))

    val actual = derivativeState(instrument)

    assertThat(actual.instrument).isEqualTo(instrument)
    assertThat(actual.position.instrument).isEqualTo(instrument)
    assertThat(actual.position.longSide!!.size).isEqualTo(bd(2))
    assertThat(actual.position.longSide!!.entryPrice).isEqualTo(bd(3000))
    assertThat(actual.position.shortSide).isNull()
    assertThat(actual.position.mode).isEqualTo(PositionMode.NETTING)
    assertThat(actual.collateral.total).isEqualTo(bd(1000))
    assertThat(actual.collateral.available).isEqualTo(bd(800))
  }

  @Test
  fun `a USDC perpetual is asked for by Bybit's own symbol`() {
    stubMarginMode("REGULAR_MARGIN")
    val asked = mutableListOf<String?>()
    client.positions = { _, symbol, _ ->
      asked += symbol
      emptyList()
    }
    stubWallet(unifiedWalletFixture())

    val actual = derivativeState(Instrument.Perp("BTC", "USDC"))

    assertThat(asked).containsExactly("BTCPERP")
    assertThat(actual.position.longSide).isNull()
    assertThat(actual.position.shortSide).isNull()
    assertThat(actual.leverageSetting).isEqualTo(MarketLeverageSetting.Unknown())
  }

  @Test
  fun `a flat hedge leg is no side at all`() {
    stubMarginMode("REGULAR_MARGIN")
    client.positions = { category, symbol, _ ->
      check(category == BybitProductType.linear && symbol == "BTCUSDT")
      listOf(
          bybitV5PositionFixture()
              .copy(
                  positionIdx = 1,
                  symbol = "BTCUSDT",
                  side = BybitSideV5.Buy,
                  size = bd(1),
                  avgPrice = bd(60000),
                  markPrice = bd(61000),
                  unrealisedPnl = bd(1000)),
          bybitV5PositionFixture()
              .copy(
                  positionIdx = 2,
                  symbol = "BTCUSDT",
                  side = null,
                  size = bd(0),
                  avgPrice = bd(0),
                  markPrice = bd(61000),
                  unrealisedPnl = bd(0)))
    }
    stubWallet(unifiedWalletFixture())

    val actual = derivativeState(btcPerp)

    assertThat(actual.position.longSide!!.markPrice).isEqualTo(bd(61000))
    assertThat(actual.position.shortSide).isNull()
    assertThat(actual.position.mode).isEqualTo(PositionMode.HEDGING)
  }

  @Test
  fun `liqPrice is the position's liquidation price, and none when Bybit sends none or zero`() {
    val open = open("BTCUSDT").copy(liqPrice = bd(37688))
    val linearUsdt =
        inTurn(
            listOf(open), listOf(open.copy(liqPrice = null)), listOf(open.copy(liqPrice = bd(0))))
    client.positions = { category, _, settleCoin ->
      if (category == BybitProductType.linear && settleCoin == "USDT") linearUsdt() else emptyList()
    }
    client.symbols = mapOf(BybitProductType.linear to mapOf("BTCUSDT" to btcPerp))

    fun liquidationPrice() =
        runBlocking { testObj.openPositions(arbitraryCredentials) }
            .single()
            .longSide!!
            .liquidationPrice

    assertThat(liquidationPrice()).isEqualTo(bd(37688))
    assertThat(liquidationPrice()).isNull()
    // A liquidation price of zero means that no price liquidates the position.
    assertThat(liquidationPrice()).isNull()
  }

  @Test
  fun `a market Bybit lists no position for has a position with no side and no mode`() {
    stubMarginMode("REGULAR_MARGIN")
    client.positions = { _, _, _ -> emptyList() }
    stubWallet(unifiedWalletFixture())

    val actual = derivativeState(btcPerp)

    assertThat(actual.position)
        .isEqualTo(MarketPosition(instrument = btcPerp, longSide = null, shortSide = null))
    assertThat(actual.position.mode).isNull()
  }

  @Test
  fun `a cross account is one row in USD, valued at its margin balance`() {
    stubMarginMode("REGULAR_MARGIN")
    stubWallet(
        unifiedWalletFixture(
            totalInitialMargin = "12.5", totalMaintenanceMargin = "1.25", accountMMRate = "0.0179"))

    val state = runBlocking { testObj.marginStates(arbitraryCredentials) }.single()

    assertThat(state.marginGroupId).isEqualTo("account")
    assertThat(state.valueAsset).isEqualTo("USD")
    assertThat(state.collateralValue).isEqualTo(bd("69.86496983"))
    assertThat(state.initialMargin).isEqualTo(bd("12.5"))
    assertThat(state.maintenanceMargin).isEqualTo(bd("1.25"))
    assertThat(state.maintenanceMarginUsage).isEqualTo(bd("0.0179"))
  }

  @Test
  fun `a portfolio margined account is the same row valued at its total equity`() {
    stubMarginMode("PORTFOLIO_MARGIN")
    stubWallet(unifiedWalletFixture(coins = listOf(blankPortfolioMarginCoin("USDT"))))

    val state = runBlocking { testObj.marginStates(arbitraryCredentials) }.single()

    assertThat(state.marginGroupId).isEqualTo("account")
    assertThat(state.collateralValue).isEqualTo(bd("70.04614686"))
    assertThat(state.initialMargin).isEqualTo(bd("0"))
  }

  @Test
  fun `an isolated account is refused, and the mode is read on every call`() {
    client.accountInfo =
        inTurn(accountInfoFixture("REGULAR_MARGIN"), accountInfoFixture("ISOLATED_MARGIN"))
    stubWallet(unifiedWalletFixture())

    assertThat(runBlocking { testObj.marginStates(arbitraryCredentials) }.single().marginGroupId)
        .isEqualTo("account")
    assertThat(codeOf { testObj.marginStates(arbitraryCredentials) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
  }

  @Test
  fun `a blank account total is a failed read, not zero`() {
    listOf(
            "REGULAR_MARGIN" to unifiedWalletFixture(totalMarginBalance = ""),
            "REGULAR_MARGIN" to unifiedWalletFixture(totalInitialMargin = ""),
            "REGULAR_MARGIN" to unifiedWalletFixture(totalMaintenanceMargin = ""),
            "PORTFOLIO_MARGIN" to unifiedWalletFixture(totalEquity = ""),
        )
        .forEach { (mode, wallet) ->
          stubMarginMode(mode)
          stubWallet(wallet)

          assertThat(codeOf { testObj.marginStates(arbitraryCredentials) })
              .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
        }
  }

  @Test
  fun `an account with no unified wallet is a failed read of its margin`() {
    stubMarginMode("REGULAR_MARGIN")

    assertThat(codeOf { testObj.marginStates(arbitraryCredentials) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `a blank margin rate passes through as not reported`() {
    stubMarginMode("REGULAR_MARGIN")
    stubWallet(unifiedWalletFixture(accountMMRate = ""))

    assertThat(
            runBlocking { testObj.marginStates(arbitraryCredentials) }
                .single()
                .maintenanceMarginUsage)
        .isNull()
  }

  @Test
  fun `a cross market's collateral total is the same value as the margin row`() {
    stubMarginMode("REGULAR_MARGIN")
    stubHedgedBtcPositions()
    stubWallet(unifiedWalletFixture(totalAvailableBalance = "60"))

    val market = derivativeState(btcPerp)
    val row = runBlocking { testObj.marginStates(arbitraryCredentials) }.single()

    assertThat(market.collateral)
        .isEqualTo(
            MarketCollateral(
                valueAsset = row.valueAsset,
                total = row.collateralValue,
                available = bd("60"),
                walletIds = market.collateral.walletIds))
    assertThat(market.leverageSetting).isEqualTo(MarketLeverageSetting.Enabled(bd("10")))
  }

  @Test
  fun `a cross market names the wallets that count as collateral, and its settlement coin`() {
    stubMarginMode("REGULAR_MARGIN")
    stubHedgedBtcPositions()
    val held = bybitV5WalletCoinBalanceFixture()
    fun walletIdsWith(vararg coins: BybitV5WalletCoinBalance): List<String> {
      stubWallet(unifiedWalletFixture().copy(coin = coins.toList()))
      return derivativeState(btcPerp).collateral.walletIds
    }
    val counted = held.copy(coin = "BTC", marginCollateral = true, collateralSwitch = true)
    val switchedOff = held.copy(coin = "ETH", marginCollateral = true, collateralSwitch = false)
    val notTaken = held.copy(coin = "XYZ", marginCollateral = false, collateralSwitch = true)

    assertThat(walletIdsWith(counted, switchedOff, notTaken)).containsExactly("BTC", "USDT")
    assertThat(walletIdsWith()).containsExactly("USDT")
    assertThat(walletIdsWith(counted, switchedOff.copy(coin = "USDT"))).containsExactly("BTC")
  }

  @Test
  fun `a blank market total is a failed read, not zero`() {
    stubMarginMode("REGULAR_MARGIN")
    stubHedgedBtcPositions()
    stubWallet(unifiedWalletFixture(totalAvailableBalance = ""))

    assertThat(codeOf { testObj.marketState(arbitraryCredentials, btcPerp) })
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `a portfolio margined market reports leverage as disabled`() {
    stubMarginMode("PORTFOLIO_MARGIN")
    stubHedgedBtcPositions()
    stubWallet(unifiedWalletFixture())

    val market = derivativeState(btcPerp)

    assertThat(market.leverageSetting).isEqualTo(MarketLeverageSetting.Disabled)
    assertThat(market.collateral.total).isEqualTo(bd("70.04614686"))
  }

  @Test
  fun `a market whose positions carry no leverage reports it as unknown`() {
    stubMarginMode("REGULAR_MARGIN")
    client.positions = { _, _, _ -> listOf(open("BTCUSDT").copy(leverage = null)) }
    stubWallet(unifiedWalletFixture())

    assertThat(derivativeState(btcPerp).leverageSetting).isEqualTo(MarketLeverageSetting.Unknown())
  }

  @Test
  fun `an isolated market keeps its position and leverage, with collateral in the settlement coin`() {
    stubMarginMode("ISOLATED_MARGIN")
    stubHedgedBtcPositions()
    stubWallet(
        blankAccountWallet(
            walletCoinJson(
                "USDT",
                walletBalance = "61.08",
                totalPositionIM = "20",
                totalOrderIM = "5",
                locked = "1",
                bonus = "0.5"),
            walletCoinJson("BTC", walletBalance = "0.00011992")))

    val market = derivativeState(btcPerp)

    assertThat(market.position.longSide!!.size).isEqualTo(bd(1))
    assertThat(market.leverageSetting).isEqualTo(MarketLeverageSetting.Enabled(bd("10")))
    assertThat(market.collateral)
        .isEqualTo(MarketCollateral("USDT", bd("61.08"), bd("34.58"), walletIds = listOf("USDT")))
  }

  @Test
  fun `an isolated inverse market's collateral is in its base coin`() {
    val inverse = Instrument.PerpInv("BTC", "USD")
    stubMarginMode("ISOLATED_MARGIN")
    client.positions = { category, symbol, _ ->
      check(category == BybitProductType.inverse && symbol == "BTCUSD")
      listOf(bybitV5PositionFixture().copy(positionIdx = 0, size = bd(0), leverage = bd(5)))
    }
    stubWallet(blankAccountWallet(walletCoinJson("BTC", walletBalance = "0.00011992")))

    val market = derivativeState(inverse)

    assertThat(market.collateral)
        .isEqualTo(
            MarketCollateral("BTC", bd("0.00011992"), bd("0.00011992"), walletIds = listOf("BTC")))
  }

  @Test
  fun `an isolated market in a coin the wallet does not hold has no collateral`() {
    stubMarginMode("ISOLATED_MARGIN")
    stubHedgedBtcPositions()
    stubWallet(blankAccountWallet(walletCoinJson("BTC", walletBalance = "0.00011992")))

    val market = derivativeState(btcPerp)

    assertThat(market.collateral)
        .isEqualTo(MarketCollateral("USDT", bd(0), bd(0), walletIds = listOf("USDT")))
  }

  @Test
  fun `locked spot funds are excluded consistently from wallets and portfolio state`() {
    val coin =
        bybitV5WalletCoinBalanceFixture()
            .copy(coin = "BTC", walletBalance = bd(2), locked = bd(1), availableToWithdraw = bd(0))
    stubWallet(bybitV5WalletBalanceFixture().copy(coin = listOf(coin)))

    val wallet = runBlocking { testObj.wallets(arbitraryCredentials) }.single()
    val state =
        runBlocking { testObj.marketState(arbitraryCredentials, Instrument.Spot("BTC", "USDT")) }
            as MarketState.Spot

    assertThat(wallet.available).isEqualTo(bd(1))
    assertThat(state.base.available).isEqualTo(wallet.available)
    assertThat(state.quote.available).isEqualTo(bd(0))
  }

  @Test
  fun `a market that is not spot or a perpetual has no state`() {
    val future = Instrument.Future("BTC", "USDT", java.time.LocalDate.parse("2026-12-25"))

    assertThat(codeOf { testObj.marketState(arbitraryCredentials, future) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.calls).isEmpty()
  }

  private fun derivativeState(instrument: Instrument): MarketState.Derivative =
      runBlocking { testObj.marketState(arbitraryCredentials, instrument) }
          as MarketState.Derivative

  private fun stubMarginMode(mode: String) {
    client.accountInfo = { accountInfoFixture(mode) }
  }

  private fun stubWallet(wallet: BybitV5WalletBalance) {
    client.walletBalances = { listOf(wallet) }
  }

  /** Side 1 of the hedged position is open and side 2 is flat. */
  private fun stubHedgedBtcPositions() {
    client.positions = { category, symbol, _ ->
      check(category == BybitProductType.linear && symbol == "BTCUSDT")
      listOf(
          bybitV5PositionFixture()
              .copy(
                  positionIdx = 1,
                  symbol = "BTCUSDT",
                  side = BybitSideV5.Buy,
                  size = bd(1),
                  leverage = bd("10")),
          bybitV5PositionFixture()
              .copy(
                  positionIdx = 2,
                  symbol = "BTCUSDT",
                  side = null,
                  size = bd(0),
                  leverage = bd("10")))
    }
  }

  /** Account-wide fields do not apply in isolated margin, so Bybit leaves them blank. */
  private fun blankAccountWallet(vararg coins: String) =
      unifiedWalletFixture(
          totalEquity = "",
          totalMarginBalance = "",
          totalAvailableBalance = "",
          totalInitialMargin = "",
          totalMaintenanceMargin = "",
          accountMMRate = "",
          coins = coins.toList())

  /** On a portfolio margin account the margin fields of each coin are blank. */
  private fun blankPortfolioMarginCoin(coin: String) =
      """{"coin":"$coin","equity":"61.08001472","usdValue":"60.98729526","walletBalance":"61.08001472","unrealisedPnl":"0","totalPositionIM":"","totalPositionMM":"","totalOrderIM":"","locked":"0","bonus":"0","collateralSwitch":true,"marginCollateral":true,"borrowAmount":"0","availableToBorrow":"","availableToWithdraw":"","accruedInterest":"0","cumRealisedPnl":"0"}"""
}
