package io.plurex.sdk.provider.valr.client

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.NativeFeedSignal
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

interface ValrClientPublicApi {

  suspend fun currencyPairs(): List<ValrCurrencyPair>

  suspend fun marketSummary(): List<ValrMarketSummary>

  suspend fun marketSummary(pair: Instrument): ValrMarketSummary

  suspend fun orderTypes(): List<ValrMarketOrderTypes>

  /**
   * Instruments by symbol, from the last time [currencyPairs] was read. This function reads the
   * pairs only if they have never been read, because loading and refreshing the host's markets
   * reads them.
   */
  suspend fun symbolsToInstruments(): Map<String, Instrument>

  /** Reloads the cache for symbols listed after it was built; reloads are rate limited. */
  suspend fun refreshSymbolsToInstruments(): Map<String, Instrument>
}

/**
 * Instruments by symbol, including every one of [symbols]. Reloads the cache once if a symbol is
 * unknown. Throws [ErrorCodes.UPSTREAM_FAILURE] if VALR still does not list it. An instrument is
 * never rebuilt from its symbol.
 */
suspend fun ValrClientPublicApi.symbolsToInstrumentsCovering(
    symbols: Collection<String>
): Map<String, Instrument> {
  val instruments = symbolsToInstruments()
  if (instruments.keys.containsAll(symbols)) return instruments
  val refreshed = refreshSymbolsToInstruments()
  val unknown = symbols.filterNot { it in refreshed }.distinct()
  if (unknown.isNotEmpty())
      throw valrError(ErrorCodes.UPSTREAM_FAILURE, "VALR does not list pairs $unknown")
  return refreshed
}

fun Map<String, Instrument>.valrInstrument(symbol: String): Instrument =
    this[symbol] ?: throw valrError(ErrorCodes.UPSTREAM_FAILURE, "VALR does not list pair $symbol")

interface ValrClientPrivateApi {

  suspend fun submitLimitOrder(
      credential: Credential.ApiKey,
      newOrder: ValrLimitOrderNew
  ): ValrOrderCreatedResponse

  suspend fun submitStopLimitOrder(
      credential: Credential.ApiKey,
      newOrder: ValrStopLimitOrderNew
  ): ValrOrderCreatedResponse

  suspend fun submitMarketOrder(
      credential: Credential.ApiKey,
      newOrder: ValrMarketOrderNew
  ): ValrOrderCreatedResponse

  suspend fun orderStatus(credential: Credential.ApiKey, request: ValrOrderRequest): ValrStatusOrder

  suspend fun orderStatusByCustomerOrderId(
      credential: Credential.ApiKey,
      pair: Instrument,
      customerOrderId: String
  ): ValrStatusOrder

  suspend fun openOrders(credential: Credential.ApiKey): List<ValrOpenOrder>

  suspend fun openConditionalOrders(credential: Credential.ApiKey): List<ValrOpenConditionalOrder>

  suspend fun conditionalOrderStatus(
      credential: Credential.ApiKey,
      pair: Instrument,
      orderId: String
  ): ValrOpenConditionalOrder

  suspend fun orderHistory(
      credential: Credential.ApiKey,
      market: Instrument? = null,
      skip: Int = 0,
      limit: Int = 100,
      startTime: Instant? = null,
      endTime: Instant? = null,
      statuses: List<String>? = null,
      excludeFailures: Boolean? = null,
      showZeroVolumeCancels: Boolean? = null
  ): List<ValrHistoryOrder>

  suspend fun orderHistorySummary(credential: Credential.ApiKey, orderId: String): ValrHistoryOrder

  suspend fun accountTradeHistory(
      credential: Credential.ApiKey,
      market: Instrument? = null,
      skip: Int = 0,
      limit: Int = 100,
      startTime: Instant? = null,
      endTime: Instant? = null
  ): List<ValrAccountTrade>

  suspend fun transactionHistory(
      credential: Credential.ApiKey,
      skip: Int = 0,
      limit: Int = 100,
      transactionTypes: List<String>? = null,
      currency: String? = null,
      startTime: Instant? = null,
      endTime: Instant? = null
  ): List<ValrTransactionRecord>

  suspend fun cancelOrder(credential: Credential.ApiKey, request: ValrOrderRequest)

  suspend fun cancelAllOrders(credential: Credential.ApiKey): List<ValrCancelledOrder>

  suspend fun cancelAllOrdersForPair(
      credential: Credential.ApiKey,
      pair: Instrument
  ): List<ValrCancelledOrder>

  suspend fun cancelAllConditionalOrders(credential: Credential.ApiKey): List<ValrCancelledOrder>

  suspend fun cancelAllConditionalOrdersForPair(
      credential: Credential.ApiKey,
      pair: Instrument
  ): List<ValrCancelledOrder>

  suspend fun myBalances(credential: Credential.ApiKey): List<ValrAccount>

  suspend fun accountMarginInformation(credential: Credential.ApiKey): ValrAccountMarginInformation

  suspend fun accountMarginStatus(credential: Credential.ApiKey): ValrAccountMarginStatus

  suspend fun accountLeverageInformation(
      credential: Credential.ApiKey,
      market: Instrument
  ): ValrAccountLeverageInformation

  suspend fun setAccountLeverage(
      credential: Credential.ApiKey,
      market: Instrument,
      leverage: ValrSetLeverageRequest
  )

  suspend fun openLoans(credential: Credential.ApiKey): List<ValrLoan>

  suspend fun openFuturesPositions(credential: Credential.ApiKey): List<ValrPosition>

  /**
   * The account's order, trade and transaction pushes, over an account stream that is opened when
   * the flow is collected. It first sends [NativeFeedSignal.Live], once VALR has authenticated the
   * socket, and then each push. Each collection opens a separate socket. The flow always ends with
   * an error, and it does not reconnect.
   */
  fun subscribeToAccount(
      credential: Credential.ApiKey
  ): Flow<NativeFeedSignal<ValrAccountSubMessage>>
}

interface ValrClientApi : ValrClientPrivateApi, ValrClientPublicApi
