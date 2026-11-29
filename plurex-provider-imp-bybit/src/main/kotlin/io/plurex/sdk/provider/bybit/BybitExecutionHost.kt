package io.plurex.sdk.provider.bybit

import io.plurex.sdk.execution.CancelAllOrdersCapabilities
import io.plurex.sdk.execution.CancelOrderCapabilities
import io.plurex.sdk.execution.CancelOrdersCapabilities
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.CursorQueryCapability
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
import io.plurex.sdk.execution.InstrumentType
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
import io.plurex.sdk.provider.bybit.client.BybitV5Client
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.host.markets.BybitMarkets
import io.plurex.sdk.provider.bybit.host.portfolio.BybitPortfolio
import java.math.BigDecimal
import kotlinx.coroutines.flow.Flow

/**
 * Bybit as an execution host, over its V5 API. So far it serves the markets and an account's
 * portfolio; every other call is refused as not supported, and the description says so.
 */
class BybitExecutionHost(
    client: BybitV5ClientApi,
    private val markets: MarketCatalogue = MarketCatalogue(load = BybitMarkets(client)::load),
) : ExecutionHost {
  private val portfolio = BybitPortfolio(client)

  override val host =
      Host(
          id = BYBIT_ID,
          kind = HostKind.Exchange,
          capabilities = CAPABILITIES,
          supportedInstrumentTypes =
              listOf(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV),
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

  override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order =
      notSupported("getOrder")

  override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> =
      notSupported("getOrders")

  override suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> = notSupported("listOpenOrders")

  override suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> = notSupported("listClosedOrders")

  override suspend fun listFills(
      credential: Credential,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> = notSupported("listFills")

  override suspend fun listTransactions(
      credential: Credential,
      cursor: String?
  ): Page<Transaction> = notSupported("listTransactions")

  override suspend fun getMarketLeverage(
      credential: Credential,
      instrument: Instrument,
  ): MarketLeverageSetting = notSupported("getMarketLeverage")

  override suspend fun getMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
  ): PositionMode = notSupported("getMarketPositionMode")

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order =
      notSupported("submitOrder")

  override suspend fun cancelOrder(credential: Credential, order: OrderIdentifier): Unit =
      notSupported("cancelOrder")

  override suspend fun cancelOrders(
      credential: Credential,
      orders: OrderIdentifiers,
  ): List<CancelResult> = notSupported("cancelOrders")

  override suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope): Unit =
      notSupported("cancelAllOrders")

  override suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting = notSupported("setMarketLeverage")

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode = notSupported("setMarketPositionMode")

  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> =
      notSupported("subscribeToOrders")

  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> =
      notSupported("subscribeToTransactions")

  /** The credential as Bybit's client takes it, refused before any call when it is not one. */
  private fun apiKey(credential: Credential): Credential.ApiKey =
      (credential as? Credential.ApiKey)?.takeIf { it.hostId == host.id }
          ?: throw bybitError(
              ErrorCodes.INVALID_CREDENTIAL, "Bybit takes an API key issued for ${host.id}")

  private companion object {
    val NOT = CursorQueryCapability.NOT_SUPPORTED

    /** Only what is implemented is declared: no order, fill, transaction, setting or stream. */
    val CAPABILITIES =
        HostCapabilities(
            getOrder = GetOrderCapabilities(false, false),
            getOrders = GetOrdersCapabilities(false, false, false),
            listOpenOrders = ListOpenOrdersCapabilities(NOT, NOT),
            listClosedOrders = ListClosedOrdersCapabilities(NOT, NOT, NOT, NOT, NOT, NOT),
            listFills = ListFillsCapabilities(NOT, NOT, NOT),
            listTransactions = NOT,
            submitOrder = SubmitOrderCapabilities(supportsClientOrderId = false),
            cancelOrder = CancelOrderCapabilities(false, false),
            cancelOrders = CancelOrdersCapabilities(false, false, false),
            cancelAllOrders = CancelAllOrdersCapabilities(false, false),
            supportsGetMarketLeverage = false,
            supportsSetMarketLeverage = false,
            supportsGetMarketPositionMode = false,
            supportsSetMarketPositionMode = false,
            supportsSubscribeToOrders = false,
            supportsSubscribeToTransactions = false,
            supportedTransactionTypes = emptyList(),
        )
  }
}

/** What a call that is not implemented yet is refused with. */
private fun notSupported(call: String): Nothing =
    throw bybitError(ErrorCodes.NOT_SUPPORTED, "Bybit's host does not support $call yet")

/** The provider for Bybit: one host, the exchange itself. */
class BybitProvider(client: BybitV5ClientApi = BybitV5Client()) : ExecutionHostSource {
  private val host = BybitExecutionHost(client)

  override suspend fun hosts(): List<ExecutionHost> = listOf(host)
}
