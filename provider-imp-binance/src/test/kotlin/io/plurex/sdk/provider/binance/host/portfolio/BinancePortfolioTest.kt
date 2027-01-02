package io.plurex.sdk.provider.binance.host.portfolio

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.execution.WalletsQuery
import io.plurex.sdk.execution.name
import io.plurex.sdk.provider.binance.ACCOUNT
import io.plurex.sdk.provider.binance.FakeBinanceClient
import io.plurex.sdk.provider.binance.FakeBinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.host.account.BinanceTransactions
import io.plurex.sdk.provider.binance.host.settings.BinanceSettings
import io.plurex.sdk.provider.binance.isNumber
import io.plurex.sdk.provider.binance.refuse
import io.plurex.sdk.provider.binance.warmMarkets
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Tests an account's wallets, positions, margin, settings and transactions. The spot balances have
 * the format that its test network sent. The futures responses come from Binance's documentation.
 */
class BinancePortfolioTest {
  private val binance = FakeBinanceClient()
  private val exchangeInfo = FakeBinanceExchangeInfo()
  private val markets = warmMarkets(exchangeInfo)
  private val settings = BinanceSettings(binance)
  private val testObj = BinancePortfolio(binance, markets, settings)
  private val account: Credential.ApiKey = ACCOUNT
  private val perp = Instrument.Perp("BTC", "USDT")
  private val inverse = Instrument.PerpInv("BTC", "USD")

  private val spotAccount =
      """{"balances":[{"asset":"BTC","free":"1.00009000","locked":"0.00000000"},
        {"asset":"USDT","free":"9949.99780310","locked":"45.00000000"}]}"""
  private val usdmAccount =
      """{"totalInitialMargin":"11","totalMaintMargin":"2","totalMarginBalance":"130",
        "availableBalance":"119","assets":[
        {"asset":"USDT","walletBalance":"100","unrealizedProfit":"5","marginBalance":"105",
         "maintMargin":"2","initialMargin":"10","availableBalance":"95"},
        {"asset":"USDC","walletBalance":"0","unrealizedProfit":"0","marginBalance":"0",
         "maintMargin":"0","initialMargin":"0","availableBalance":"0"}]}"""
  private val hedged =
      """[{"symbol":"BTCUSDT","positionSide":"LONG","positionAmt":"0.010","entryPrice":"55000",
        "markPrice":"56000","unRealizedProfit":"10","liquidationPrice":"0","marginAsset":"USDT"},
        {"symbol":"BTCUSDT","positionSide":"SHORT","positionAmt":"-0.004","entryPrice":"57000",
        "markPrice":"56000","unRealizedProfit":"4","liquidationPrice":"80000","marginAsset":"USDT"},
        {"symbol":"BTCUSDT_261225","positionSide":"BOTH","positionAmt":"1","entryPrice":"1"}]"""

  @Test
  fun `each account's assets are wallets of its own, with what is free to trade`() {
    binance.on("GET", BinanceProduct.spot, "v3/account") { spotAccount }
    binance.on("GET", BinanceProduct.usdm, "v3/balance") {
      """[{"asset":"USDT","balance":"100","availableBalance":"95"},
        {"asset":"BNB","balance":"0","availableBalance":"0"}]"""
    }
    binance.on("GET", BinanceProduct.coinm, "v1/balance") {
      """[{"asset":"BTC","balance":"0.5","withdrawAvailable":"0.4","availableBalance":"0.45"}]"""
    }

    val wallets = runBlocking { testObj.wallets(account) }

    assertThat(
            wallets.map {
              "${it.id} ${it.group} ${it.asset} ${it.total.toPlainString()} ${it.available.toPlainString()}"
            })
        .containsExactly(
            "SPOT:BTC SPOT BTC 1.00009000 1.00009000",
            "SPOT:USDT SPOT USDT 9994.99780310 9949.99780310",
            "USDM_FUTURES:USDT USDM_FUTURES USDT 100 95",
            "COINM_FUTURES:BTC COINM_FUTURES BTC 0.5 0.45")
    assertThat(binance.asked.first().parameters).isEqualTo(mapOf("omitZeroBalances" to "true"))
  }

  @Test
  fun `only the accounts of the groups asked for are read`() {
    binance.on("GET", BinanceProduct.coinm, "v1/balance") {
      """[{"asset":"BTC","balance":"0.5","withdrawAvailable":"0.4","availableBalance":"0.45"}]"""
    }

    val wallets = runBlocking { testObj.wallets(account, WalletsQuery(listOf("COINM_FUTURES"))) }

    assertThat(wallets.map { it.id }).containsExactly("COINM_FUTURES:BTC")
    assertThat(binance.asked.size).isEqualTo(1)
  }

  @Test
  fun `a hedged position has a side each, and one in a market the host does not list is left out`() {
    binance.on("GET", BinanceProduct.usdm, "v3/positionRisk") { hedged }
    binance.on("GET", BinanceProduct.coinm, "v1/positionRisk") {
      """[{"symbol":"BTCUSD_PERP","positionSide":"BOTH","positionAmt":"-3","entryPrice":"55000.1",
        "markPrice":"56000","unRealizedProfit":"-0.0001","liquidationPrice":"90000",
        "marginAsset":"BTC","leverage":"20"},
        {"symbol":"ETHUSD_PERP","positionSide":"BOTH","positionAmt":"0","leverage":"20"}]"""
    }

    val positions = runBlocking { testObj.openPositions(account) }

    assertThat(positions.map { it.instrument.name() })
        .containsExactly("BTC-USDT-PERP", "BTC-USD-PERPINV")
    val linear = positions.first()
    assertThat(linear.mode).isEqualTo(PositionMode.HEDGING)
    assertThat(linear.longSide?.size).isNumber("0.01")
    assertThat(linear.longSide?.liquidationPrice).isNull()
    assertThat(linear.longSide?.unrealizedPnl).isEqualTo(AssetValue("USDT", BigDecimal("10")))
    assertThat(linear.shortSide?.size).isNumber("0.004")
    assertThat(linear.shortSide?.liquidationPrice).isNumber("80000")
    val short = positions.last()
    assertThat(short.mode).isEqualTo(PositionMode.NETTING)
    assertThat(short.longSide).isNull()
    assertThat(short.shortSide?.size).isNumber("3")
    assertThat(short.shortSide?.unrealizedPnl?.asset).isEqualTo("BTC")
  }

  @Test
  fun `a hedged COIN-M position is hedged wherever Binance lists its empty row for both sides`() {
    binance.on("GET", BinanceProduct.usdm, "v3/positionRisk") { "[]" }
    val sides =
        listOf("LONG" to "2", "SHORT" to "-1", "BOTH" to "0").map { (side, size) ->
          """{"symbol":"BTCUSD_PERP","positionSide":"$side","positionAmt":"$size",
            "entryPrice":"55000","leverage":"20"}"""
        }

    for (rows in listOf(sides, sides.reversed())) {
      binance.on("GET", BinanceProduct.coinm, "v1/positionRisk") { rows.toString() }
      val position = runBlocking { testObj.openPositions(account) }.single()
      assertThat(position.mode).isEqualTo(PositionMode.HEDGING)
      assertThat(position.longSide?.size).isNumber("2")
      assertThat(position.shortSide?.size).isNumber("1")
    }
  }

  @Test
  fun `a position in a coin named in Chinese is given`() {
    exchangeInfo.lists(BinanceProduct.usdm, "币安人生")
    val testObj = BinancePortfolio(binance, warmMarkets(exchangeInfo), settings)
    binance.on("GET", BinanceProduct.usdm, "v3/positionRisk") {
      hedged.replace("\"BTCUSDT\"", "\"币安人生USDT\"")
    }
    binance.on("GET", BinanceProduct.coinm, "v1/positionRisk") { "[]" }

    assertThat(runBlocking { testObj.openPositions(account) }.map { it.instrument.name() })
        .containsExactly("币安人生-USDT-PERP")
  }

  @Test
  fun `a contract the account has nothing in is no position, whatever it is`() {
    binance.on("GET", BinanceProduct.usdm, "v3/positionRisk") { "[]" }
    binance.on("GET", BinanceProduct.coinm, "v1/positionRisk") {
      """[{"symbol":"GONEUSD_PERP","positionSide":"BOTH","positionAmt":"0"}]"""
    }
    val reads = exchangeInfo.reads

    assertThat(runBlocking { testObj.openPositions(account) }).isEmpty()

    assertThat(exchangeInfo.reads).isEqualTo(reads)
  }

  @Test
  fun `a position in a market listed since is given, in what the contract settles in`() {
    exchangeInfo.lists(BinanceProduct.usdm, "NEW")
    binance.on("GET", BinanceProduct.usdm, "v3/positionRisk") {
      """[{"symbol":"NEWUSDT","positionSide":"BOTH","positionAmt":"2","unRealizedProfit":"3"}]"""
    }
    binance.on("GET", BinanceProduct.coinm, "v1/positionRisk") { "[]" }

    val position = runBlocking { testObj.openPositions(account) }.single()

    assertThat(position.instrument).isEqualTo(Instrument.Perp("NEW", "USDT"))
    assertThat(position.longSide?.unrealizedPnl).isEqualTo(AssetValue("USDT", BigDecimal("3")))
  }

  @Test
  fun `a futures account's margin is each asset's, or the account's as one where it margins them together`() {
    var together = false
    binance.on("GET", BinanceProduct.usdm, "v3/account") { usdmAccount }
    binance.on("GET", BinanceProduct.usdm, "v1/multiAssetsMargin") {
      """{"multiAssetsMargin":$together}"""
    }
    binance.on("GET", BinanceProduct.coinm, "v1/account") {
      """{"assets":[{"asset":"BTC","walletBalance":"0.5","unrealizedProfit":"0","marginBalance":"0.5",
        "maintMargin":"0.05","initialMargin":"0.1","availableBalance":"0.4"}]}"""
    }

    val apart = runBlocking { testObj.marginStates(account) }
    together = true
    val asOne = runBlocking { testObj.marginStates(account) }

    assertThat(apart.map { "${it.marginGroupId} ${it.valueAsset}" })
        .containsExactly("usdm:USDT USDT", "coinm:BTC BTC")
    assertThat(apart.first().collateralValue).isNumber("105")
    assertThat(apart.first().initialMargin).isNumber("10")
    assertThat(apart.first().maintenanceMargin).isNumber("2")
    assertThat(apart.last().maintenanceMarginUsage).isNumber("0.1")
    assertThat(asOne.map { "${it.marginGroupId} ${it.valueAsset}" })
        .containsExactly("usdm USD", "coinm:BTC BTC")
    assertThat(asOne.first().collateralValue).isNumber("130")
    assertThat(asOne.first().initialMargin).isNumber("11")
  }

  @Test
  fun `a market's state is what the account can trade there`() {
    binance.on("GET", BinanceProduct.spot, "v3/account") { spotAccount }
    binance.on("GET", BinanceProduct.usdm, "v3/account") { usdmAccount }
    binance.on("GET", BinanceProduct.usdm, "v1/multiAssetsMargin") {
      """{"multiAssetsMargin":false}"""
    }
    binance.on("GET", BinanceProduct.usdm, "v1/symbolConfig") {
      """[{"symbol":"BTCUSDT","marginType":"CROSSED","isAutoAddMargin":false,"leverage":21,"maxNotionalValue":"1000000"}]"""
    }
    binance.on("GET", BinanceProduct.usdm, "v3/positionRisk") { "[]" }

    val spot = runBlocking {
      testObj.marketState(account, markets.get(Instrument.Spot("BTC", "USDT")))
    }
    val derivative = runBlocking { testObj.marketState(account, markets.get(perp)) }

    spot as MarketState.Spot
    assertThat(spot.base.available).isNumber("1.00009")
    assertThat(spot.quote.available).isNumber("9949.9978031")
    assertThat(listOf(spot.base.walletId, spot.quote.walletId))
        .containsExactly("SPOT:BTC", "SPOT:USDT")
    derivative as MarketState.Derivative
    assertThat(derivative.leverageSetting)
        .isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("21")))
    assertThat(derivative.collateral.valueAsset).isEqualTo("USDT")
    assertThat(derivative.collateral.total).isNumber("105")
    assertThat(derivative.collateral.available).isNumber("95")
    assertThat(derivative.collateral.walletIds).containsExactly("USDM_FUTURES:USDT")
    // Binance returns no row for a market without a position, so its mode is unknown.
    assertThat(derivative.position.longSide).isNull()
    assertThat(derivative.position.mode).isNull()
    assertThat(binance.asked("GET", "v3/positionRisk").single().parameters)
        .isEqualTo(mapOf("symbol" to "BTCUSDT"))
  }

  @Test
  fun `with multi-assets margin a market's collateral names every wallet the account holds`() {
    binance.on("GET", BinanceProduct.usdm, "v3/account") {
      usdmAccount
          .replace("\"asset\":\"USDT\"", "\"asset\":\"BNB\"")
          .replace("\"asset\":\"USDC\"", "\"asset\":\"USDT\"")
    }
    binance.on("GET", BinanceProduct.usdm, "v1/multiAssetsMargin") {
      """{"multiAssetsMargin":true}"""
    }
    binance.on("GET", BinanceProduct.usdm, "v1/symbolConfig") {
      """[{"symbol":"BTCUSDT","marginType":"CROSSED","isAutoAddMargin":false,"leverage":21,"maxNotionalValue":"1000000"}]"""
    }
    binance.on("GET", BinanceProduct.usdm, "v3/positionRisk") { "[]" }

    val state = runBlocking { testObj.marketState(account, markets.get(perp)) }

    val collateral = (state as MarketState.Derivative).collateral
    assertThat(collateral.valueAsset).isEqualTo("USD")
    // The account holds no USDT, which is what the market settles in.
    assertThat(collateral.walletIds).containsExactly("USDM_FUTURES:BNB", "USDM_FUTURES:USDT")
  }

  @Test
  fun `leverage is read and set a symbol at a time, and COIN-M says it with the position`() {
    binance.on("GET", BinanceProduct.coinm, "v1/positionRisk") {
      """[{"symbol":"BTCUSD_PERP","positionAmt":"0","leverage":"20"},
        {"symbol":"BTCUSD_261225","positionAmt":"0","leverage":"5"}]"""
    }
    binance.on("POST", BinanceProduct.usdm, "v1/leverage") {
      """{"leverage":7,"maxNotionalValue":"1000000","symbol":"BTCUSDT"}"""
    }

    val read = runBlocking { settings.leverage(account, markets.get(inverse)) }
    val set = runBlocking { settings.setLeverage(account, markets.get(perp), BigDecimal("7.0")) }

    assertThat(read).isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("20")))
    assertThat(binance.asked.first().parameters).isEqualTo(mapOf("pair" to "BTCUSD"))
    assertThat(set).isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("7")))
    assertThat(binance.asked.last().parameters)
        .isEqualTo(mapOf("symbol" to "BTCUSDT", "leverage" to "7"))
  }

  @Test
  fun `the position mode is the account's, and setting the mode it is in is no failure`() {
    binance.on("GET", BinanceProduct.usdm, "v1/positionSide/dual") {
      """{"dualSidePosition":true}"""
    }
    binance.on("POST", BinanceProduct.usdm, "v1/positionSide/dual") {
      refuse(-4059, "No need to change position side.")
    }
    binance.on("POST", BinanceProduct.coinm, "v1/positionSide/dual") {
      """{"code":200,"msg":"success"}"""
    }

    runBlocking {
      assertThat(settings.positionMode(account, markets.get(perp))).isEqualTo(PositionMode.HEDGING)
      assertThat(settings.setPositionMode(account, markets.get(perp), PositionMode.HEDGING))
          .isEqualTo(PositionMode.HEDGING)
      assertThat(settings.setPositionMode(account, markets.get(inverse), PositionMode.NETTING))
          .isEqualTo(PositionMode.NETTING)
    }

    assertThat(binance.asked.last().parameters).isEqualTo(mapOf("dualSidePosition" to "false"))
  }

  @Test
  fun `the postings are the two income histories as one, newest first, each kind read`() {
    val now = Instant.fromEpochMilliseconds(1_796_300_000_000)
    val clock =
        object : Clock {
          override fun now() = now
        }
    val t = now.toEpochMilliseconds()
    binance.on("GET", BinanceProduct.usdm, "v1/income") { asked ->
      if (t - 1000 !in
          asked.parameters.getValue("startTime").toLong()..asked.parameters
                  .getValue("endTime")
                  .toLong())
          "[]"
      else
          """[{"symbol":"BTCUSDT","incomeType":"COMMISSION","income":"-0.02","asset":"USDT",
            "info":"8886774","time":${t - 1000},"tranId":9689322392,"tradeId":"2059192"},
            {"symbol":"","incomeType":"TRANSFER","income":"50","asset":"USDT","info":"TRANSFER",
            "time":${t - 3000},"tranId":9689322393,"tradeId":""},
            {"symbol":"BTCUSDT_261225","incomeType":"REALIZED_PNL","income":"1.5","asset":"USDT",
            "info":"","time":${t - 4000},"tranId":9689322394,"tradeId":"77"}]"""
    }
    binance.on("GET", BinanceProduct.coinm, "v1/income") { asked ->
      if (t - 2000 !in
          asked.parameters.getValue("startTime").toLong()..asked.parameters
                  .getValue("endTime")
                  .toLong())
          "[]"
      else
          """[{"symbol":"BTCUSD_PERP","incomeType":"FUNDING_FEE","income":"-0.00000012",
            "asset":"BTC","info":"","time":${t - 2000},"tranId":"8868231395881","tradeId":""}]"""
    }
    val transactions = BinanceTransactions(binance, markets, clock = clock)

    val page = runBlocking { transactions.list(account, null) }

    assertThat(page.items.map { "${it.id} ${it.type}" })
        .containsExactly(
            "usdm:COMMISSION:9689322392 ${TransactionType.TRADING_FEE}",
            "coinm:FUNDING_FEE:8868231395881 ${TransactionType.FUNDING_PAYMENT}",
            "usdm:TRANSFER:9689322393 ${TransactionType.TRANSFER}",
            "usdm:REALIZED_PNL:9689322394 ${TransactionType.SETTLEMENT}")
    val fee = page.items.first()
    assertThat(fee.amount).isEqualTo(AssetValue("USDT", BigDecimal("-0.02")))
    assertThat(fee.instrument).isEqualTo(perp)
    assertThat(fee.fillId).isEqualTo("BTCUSDT:2059192")
    assertThat(fee.nativeType).isEqualTo("COMMISSION")
    assertThat(fee.walletId).isEqualTo("USDM_FUTURES:${fee.amount.asset}")
    assertThat(fee.description).isEqualTo("8886774")
    // A transaction in a market that the host does not list has no instrument and no fill ID.
    assertThat(page.items.last().instrument).isNull()
    assertThat(page.items.last().fillId).isNull()
    assertThat(page.items[2].description).isNull()

    // A host for spot alone has no transactions to read, and makes no request to Binance.
    binance.asked.clear()
    val spotOnly = BinanceTransactions(binance, markets, setOf(BinanceProduct.spot), clock)
    assertThat(runBlocking { spotOnly.list(account, null) }.items).isEmpty()
    assertThat(binance.asked).isEmpty()
  }
}
