package io.plurex.sdk.provider.valr

import io.plurex.sdk.execution.CancelAllOrdersCapabilities
import io.plurex.sdk.execution.CancelOrderCapabilities
import io.plurex.sdk.execution.CancelOrdersCapabilities
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostSource
import io.plurex.sdk.execution.Fill
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.GetOrderCapabilities
import io.plurex.sdk.execution.GetOrdersCapabilities
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.HostCapabilities
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.ListClosedOrdersCapabilities
import io.plurex.sdk.execution.ListFillsCapabilities
import io.plurex.sdk.execution.ListOpenOrdersCapabilities
import io.plurex.sdk.execution.MarginState
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketPosition
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.SubmitOrderCapabilities
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.requireCancelAllOrders
import io.plurex.sdk.execution.requireCancelOrder
import io.plurex.sdk.execution.requireCancelOrders
import io.plurex.sdk.execution.requireGetOrder
import io.plurex.sdk.execution.requireGetOrders
import io.plurex.sdk.execution.requireListClosedOrders
import io.plurex.sdk.execution.requireListFills
import io.plurex.sdk.execution.requireListOpenOrders
import io.plurex.sdk.execution.requireSubmitOrder
import io.plurex.sdk.provider.valr.client.ValrClient
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.host.account.ValrAccountTransactions
import io.plurex.sdk.provider.valr.host.markets.ValrMarkets
import io.plurex.sdk.provider.valr.host.orders.ValrOrders
import io.plurex.sdk.provider.valr.host.portfolio.ValrPortfolio
import io.plurex.sdk.provider.valr.host.settings.ValrLeverageSettings
import java.math.BigDecimal
import kotlin.time.Clock
import kotlinx.coroutines.flow.Flow

/**
 * VALR as an execution host, over its REST API. It serves the markets, an account's portfolio, its
 * orders and fills, its transactions and its leverage. VALR has no position mode to read or set,
 * and the streams are not served yet: those are refused as not supported, and the description says
 * so.
 */
class ValrExecutionHost(
    client: ValrClientApi,
    private val markets: MarketCatalogue = MarketCatalogue(load = ValrMarkets(client)::load),
    clock: Clock = Clock.System,
) : ExecutionHost {
  private val portfolio = ValrPortfolio(client, markets)
  private val orders = ValrOrders(client, markets, clock)
  private val transactions = ValrAccountTransactions(client)
  private val leverage = ValrLeverageSettings(client, markets)

  override val host =
      Host(
          id = VALR_ID,
          kind = HostKind.Exchange,
          capabilities = CAPABILITIES,
          supportedInstrumentTypes = VALR_INSTRUMENT_TYPES,
          supportedCredentialTypes = listOf(CredentialType.API_KEY),
      )

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<Market> =
      markets.list(query, cursor)

  override suspend fun getMarket(instrument: Instrument): Market = markets.get(instrument)

  override suspend fun listWallets(credential: Credential, cursor: String?): Page<Wallet> =
      Page(portfolio.wallets(apiKey(credential)))

  override suspend fun listOpenPositions(
      credential: Credential,
      cursor: String?,
  ): Page<MarketPosition> = Page(portfolio.openPositions(apiKey(credential)))

  override suspend fun listMarginStates(
      credential: Credential,
      cursor: String?
  ): Page<MarginState> = Page(portfolio.marginStates(apiKey(credential)))

  override suspend fun getMarketState(credential: Credential, instrument: Instrument): MarketState =
      portfolio.marketState(apiKey(credential), instrument)

  override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order {
    val account = apiKey(credential)
    CAPABILITIES.requireGetOrder(order)
    return this.orders.get(account, order)
  }

  override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> {
    val account = apiKey(credential)
    CAPABILITIES.requireGetOrders(orders)
    return this.orders.getSeveral(account, orders)
  }

  override suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> {
    val account = apiKey(credential)
    CAPABILITIES.requireListOpenOrders(scope)
    return orders.listOpen(account, scope, cursor)
  }

  override suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> {
    val account = apiKey(credential)
    CAPABILITIES.requireListClosedOrders(query)
    return orders.listClosed(account, query, cursor)
  }

  override suspend fun listFills(
      credential: Credential,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> {
    val account = apiKey(credential)
    CAPABILITIES.requireListFills(query)
    return orders.listFills(account, query, cursor)
  }

  override suspend fun listTransactions(
      credential: Credential,
      cursor: String?
  ): Page<Transaction> = transactions.list(apiKey(credential), cursor)

  override suspend fun getMarketLeverage(
      credential: Credential,
      instrument: Instrument,
  ): MarketLeverageSetting = leverage.get(apiKey(credential), instrument)

  override suspend fun getMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
  ): PositionMode = notSupported("VALR has no position mode to read")

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order {
    val account = apiKey(credential)
    CAPABILITIES.requireSubmitOrder(order)
    return orders.submit(account, order)
  }

  override suspend fun cancelOrder(credential: Credential, order: OrderIdentifier) {
    val account = apiKey(credential)
    CAPABILITIES.requireCancelOrder(order)
    orders.cancel(account, order)
  }

  override suspend fun cancelOrders(
      credential: Credential,
      orders: OrderIdentifiers,
  ): List<CancelResult> {
    val account = apiKey(credential)
    CAPABILITIES.requireCancelOrders(orders)
    return this.orders.cancelSeveral(account, orders)
  }

  override suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope) {
    val account = apiKey(credential)
    CAPABILITIES.requireCancelAllOrders(scope)
    orders.cancelAll(account, scope)
  }

  override suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting = this.leverage.set(apiKey(credential), instrument, leverage)

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode = notSupported("VALR has no position mode to set")

  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> =
      notSupported("VALR's host does not support subscribeToOrders yet")

  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> =
      notSupported("VALR's host does not support subscribeToTransactions yet")

  /** The credential as VALR's client takes it, refused before any call when it is not one. */
  private fun apiKey(credential: Credential): Credential.ApiKey =
      (credential as? Credential.ApiKey)?.takeIf { it.hostId == host.id }
          ?: throw valrError(
              ErrorCodes.INVALID_CREDENTIAL, "VALR takes an API key issued for ${host.id}")

  private companion object {
    val NOT = CursorQueryCapability.NOT_SUPPORTED

    /** VALR lists orders, fills and transactions newest first. */
    val NEWEST_FIRST = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

    /**
     * Only what is implemented is declared. VALR finds an order by the caller's ID only within a
     * pair, so an order is read that way only with its market; it is cancelled without one by
     * finding its pair among the open orders. VALR does not list the fills of one order.
     */
    val CAPABILITIES =
        HostCapabilities(
            getOrder =
                GetOrderCapabilities(
                    supportsByClientOrderId = false, supportsByClientOrderIdForInstrument = true),
            getOrders =
                GetOrdersCapabilities(
                    supportsByIds = true,
                    supportsByClientOrderIds = false,
                    supportsByClientOrderIdsForInstrument = true),
            listOpenOrders =
                ListOpenOrdersCapabilities(global = NEWEST_FIRST, byInstrument = NEWEST_FIRST),
            listClosedOrders =
                ListClosedOrdersCapabilities(
                    global = NEWEST_FIRST,
                    byInstrument = NEWEST_FIRST,
                    globalBefore = NEWEST_FIRST,
                    byInstrumentBefore = NEWEST_FIRST,
                    globalAfter = NEWEST_FIRST,
                    byInstrumentAfter = NEWEST_FIRST),
            listFills =
                ListFillsCapabilities(
                    byOrderId = NOT, global = NEWEST_FIRST, byInstrument = NEWEST_FIRST),
            listTransactions = NEWEST_FIRST,
            submitOrder = SubmitOrderCapabilities(supportsClientOrderId = true),
            cancelOrder =
                CancelOrderCapabilities(
                    supportsByClientOrderId = true, supportsByClientOrderIdForInstrument = true),
            cancelOrders =
                CancelOrdersCapabilities(
                    supportsByIds = true,
                    supportsByClientOrderIds = true,
                    supportsByClientOrderIdsForInstrument = true),
            cancelAllOrders =
                CancelAllOrdersCapabilities(supportsGlobal = true, supportsByInstrument = true),
            supportsGetMarketLeverage = true,
            supportsSetMarketLeverage = true,
            supportsGetMarketPositionMode = false,
            supportsSetMarketPositionMode = false,
            supportsSubscribeToOrders = false,
            supportsSubscribeToTransactions = false,
            supportedTransactionTypes = ValrAccountTransactions.SUPPORTED_TYPES,
        )
  }
}

/** What a call the host does not serve is refused with. */
private fun notSupported(why: String): Nothing = throw valrError(ErrorCodes.NOT_SUPPORTED, why)

/** The provider for VALR: one host, the exchange itself. */
class ValrProvider(client: ValrClientApi = ValrClient()) : ExecutionHostSource {
  private val host = ValrExecutionHost(client)

  override suspend fun hosts(): List<ExecutionHost> = listOf(host)
}
