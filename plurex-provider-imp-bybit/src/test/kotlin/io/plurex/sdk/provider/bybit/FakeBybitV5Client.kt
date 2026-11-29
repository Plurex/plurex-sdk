package io.plurex.sdk.provider.bybit

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.bybit.client.*

/**
 * Bybit's client with no Bybit behind it: it answers the reads the markets and the portfolio make
 * with what a test sets, counts the calls it gets, and has no answer for anything else.
 */
class FakeBybitV5Client : BybitV5ClientApi {
  var instruments: Map<BybitProductType, List<BybitInstrument>> = emptyMap()

  /** The cached symbols of each category, and what a reload of them gives. */
  var symbols: Map<BybitProductType, Map<String, Instrument>> = emptyMap()
  var refreshedSymbols: Map<BybitProductType, Map<String, Instrument>>? = null

  var accountInfo: () -> BybitV5AccountInfo = { error("No account info was set") }
  var walletBalances: () -> List<BybitV5WalletBalance> = { emptyList() }
  var positions:
      (category: BybitProductType, symbol: String?, settleCoin: String?) -> List<BybitV5Position> =
      { _, _, _ ->
        emptyList()
      }

  /** Every call made, by name. */
  val calls = mutableListOf<String>()
  val refreshes = mutableListOf<BybitProductType>()

  override suspend fun getInstruments(category: BybitProductType): List<BybitInstrument> {
    calls += "getInstruments"
    return instruments[category].orEmpty()
  }

  override suspend fun symbolsToInstruments(category: BybitProductType): Map<String, Instrument> {
    calls += "symbolsToInstruments"
    return symbols[category].orEmpty()
  }

  override suspend fun refreshSymbolsToInstruments(
      category: BybitProductType
  ): Map<String, Instrument> {
    calls += "refreshSymbolsToInstruments"
    refreshes += category
    return (refreshedSymbols ?: symbols)[category].orEmpty()
  }

  override suspend fun delistedInstrument(category: BybitProductType, symbol: String): Instrument? {
    calls += "delistedInstrument"
    return null
  }

  override suspend fun getAccountInfo(credentials: Credential.ApiKey): BybitV5AccountInfo {
    calls += "getAccountInfo"
    return accountInfo()
  }

  override suspend fun getWalletBalances(
      credentials: Credential.ApiKey,
      accountType: BybitV5AccountType,
  ): List<BybitV5WalletBalance> {
    calls += "getWalletBalances"
    check(accountType == BybitV5AccountType.UNIFIED) { "Only the unified account is read" }
    return walletBalances()
  }

  override suspend fun getPositions(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      limit: Int,
  ): List<BybitV5Position> {
    calls += "getPositions"
    return positions(category, symbol, settleCoin)
  }

  private fun unused(call: String): Nothing = error("$call is not faked")

  override suspend fun setPositionMode(credentials: Credential.ApiKey, set: PositionModeSet) =
      unused("setPositionMode")

  override suspend fun setLeverage(credentials: Credential.ApiKey, set: BybitLeverageSet) =
      unused("setLeverage")

  override suspend fun getApiKeyInformation(credentials: Credential.ApiKey) =
      unused("getApiKeyInformation")

  override suspend fun placeOrder(credentials: Credential.ApiKey, order: BybitV5NewOrder) =
      unused("placeOrder")

  override suspend fun cancelOrder(credentials: Credential.ApiKey, cancel: BybitV5CancelOrder) =
      unused("cancelOrder")

  override suspend fun cancelBatchOrders(
      credentials: Credential.ApiKey,
      request: BybitV5BatchCancelOrderRequest,
  ) = unused("cancelBatchOrders")

  override suspend fun cancelAllOrders(
      credentials: Credential.ApiKey,
      cancelAll: BybitV5CancelAllOrders,
  ) = unused("cancelAllOrders")

  override suspend fun getOrders(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      orderId: String?,
      orderLinkId: String?,
      orderFilter: BybitV5OrderFilter?,
      limit: Int,
  ) = unused("getOrders")

  override suspend fun getOrdersPage(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      cursor: String?,
      limit: Int,
  ) = unused("getOrdersPage")

  override suspend fun getOrdersHistory(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      orderId: String?,
      orderLinkId: String?,
      orderFilter: BybitV5OrderFilter?,
      limit: Int,
      cursor: String?,
      startTime: Long?,
      endTime: Long?,
  ) = unused("getOrdersHistory")

  override suspend fun getExecutions(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      orderId: String?,
      orderLinkId: String?,
      baseCoin: String?,
      settleCoin: String?,
      startTime: Long?,
      endTime: Long?,
      execType: String?,
      limit: Int,
      cursor: String?,
  ) = unused("getExecutions")

  override suspend fun getTransactionLog(
      credentials: Credential.ApiKey,
      category: BybitProductType?,
      currency: String?,
      baseCoin: String?,
      type: String?,
      startTime: Long?,
      endTime: Long?,
      limit: Int,
      cursor: String?,
  ) = unused("getTransactionLog")

  override suspend fun getCoinsBalance(
      credentials: Credential.ApiKey,
      accountType: BybitV5AccountType,
      coins: List<String>?,
  ) = unused("getCoinsBalance")

  override suspend fun getLoanAccount(credentials: Credential.ApiKey, tokenId: String?) =
      unused("getLoanAccount")

  override suspend fun getCurrencyCollateralInfo(
      credentials: Credential.ApiKey,
      currency: String?
  ) = unused("getCurrencyCollateralInfo")
}

/** Answers with each of [answers] in turn, and with the last of them from then on. */
fun <T> inTurn(vararg answers: T): () -> T {
  var next = 0
  return { answers[minOf(next++, answers.lastIndex)] }
}

private val bybitJson =
    kotlinx.serialization.json.Json {
      coerceInputValues = true
      ignoreUnknownKeys = true
      explicitNulls = false
    }

fun accountInfoFixture(mode: String): BybitV5AccountInfo =
    bybitJson.decodeFromString(
        """{"marginMode":"$mode","updatedTime":"1706778702000","unifiedMarginStatus":5,"dcpStatus":"OFF","timeWindow":0,"smpGroup":0,"isMasterTrader":false,"spotHedgingStatus":"OFF"}""")

/** A unified wallet as Bybit sent one, with only what a test varies replaced. A blank is "". */
fun unifiedWalletFixture(
    totalEquity: String = "70.04614686",
    totalMarginBalance: String = "69.86496983",
    totalAvailableBalance: String = "69.86496983",
    totalInitialMargin: String = "0",
    totalMaintenanceMargin: String = "0",
    accountMMRate: String = "0",
    coins: List<String> =
        listOf(
            walletCoinJson("BTC", walletBalance = "0.00011992"),
            walletCoinJson("USDT", walletBalance = "61.08001472")),
): BybitV5WalletBalance =
    bybitJson.decodeFromString(
        """{"accountIMRate":"0","accountMMRate":"$accountMMRate","accountIMRateByMp":"0","accountMMRateByMp":"0","accountLTV":"0","accountType":"UNIFIED",
          "totalEquity":"$totalEquity","totalWalletBalance":"69.86496983","totalMarginBalance":"$totalMarginBalance","totalAvailableBalance":"$totalAvailableBalance",
          "totalPerpUPL":"0","totalInitialMargin":"$totalInitialMargin","totalMaintenanceMargin":"$totalMaintenanceMargin","totalInitialMarginByMp":"0","totalMaintenanceMarginByMp":"0",
          "coin":[${coins.joinToString(",")}]}""")

fun walletCoinJson(
    coin: String,
    walletBalance: String,
    totalPositionIM: String = "0",
    totalOrderIM: String = "0",
    locked: String = "0",
    bonus: String = "0",
) =
    """{"coin":"$coin","equity":"$walletBalance","usdValue":"60.98729526","walletBalance":"$walletBalance","unrealisedPnl":"0","totalPositionIM":"$totalPositionIM","totalPositionMM":"0","totalOrderIM":"$totalOrderIM","locked":"$locked","bonus":"$bonus","collateralSwitch":true,"marginCollateral":true,"borrowAmount":"0","availableToBorrow":"","availableToWithdraw":"","accruedInterest":"0","cumRealisedPnl":"0"}"""
