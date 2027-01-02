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
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.ProviderFactory
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.ProviderTarget
import io.plurex.sdk.execution.SubmitOrderCapabilities
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.WalletsQuery
import io.plurex.sdk.execution.instrument
import io.plurex.sdk.execution.requireApiKey
import io.plurex.sdk.execution.requireCancelAllOrders
import io.plurex.sdk.execution.requireCancelOrder
import io.plurex.sdk.execution.requireCancelOrders
import io.plurex.sdk.execution.requireGetMarketLeverage
import io.plurex.sdk.execution.requireGetOrder
import io.plurex.sdk.execution.requireGetOrders
import io.plurex.sdk.execution.requireListClosedOrders
import io.plurex.sdk.execution.requireListFills
import io.plurex.sdk.execution.requireListOpenOrders
import io.plurex.sdk.execution.requireListTransactions
import io.plurex.sdk.execution.requireNoCursor
import io.plurex.sdk.execution.requireSetMarketLeverage
import io.plurex.sdk.execution.requireSubmitOrder
import io.plurex.sdk.execution.requireSubscribeToOrders
import io.plurex.sdk.execution.requireSubscribeToTransactions
import io.plurex.sdk.execution.requireWalletGroups
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.VenueMarketCatalogue
import io.plurex.sdk.provider.valr.client.ValrClient
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.ValrMarketDataApi
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.host.account.ValrAccountTransactions
import io.plurex.sdk.provider.valr.host.account.ValrOrderStream
import io.plurex.sdk.provider.valr.host.markets.ValrMarkets
import io.plurex.sdk.provider.valr.host.orders.ValrOrders
import io.plurex.sdk.provider.valr.host.portfolio.ValrPortfolio
import io.plurex.sdk.provider.valr.host.settings.ValrLeverageSettings
import io.plurex.sdk.provider.valr.venue.ValrVenueMarkets
import java.math.BigDecimal
import java.net.ProxySelector
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow

/**
 * VALR as an execution host, over its REST API and its account stream. It covers the markets, and
 * for an account its portfolio, orders, fills, transactions and leverage. It also streams changes
 * to the account's orders and transactions. VALR has no position mode, so reading or setting it is
 * refused as not supported, and the host's capabilities say so.
 *
 * It reads its markets from [markets]. The caller creates that catalogue and closes it.
 */
class ValrExecutionHost(
    client: ValrClientApi,
    private val markets: MarketCatalogue,
    clock: Clock = Clock.System,
) : ExecutionHost {
  private val portfolio = ValrPortfolio(client, markets)
  private val orders = ValrOrders(client, markets, clock)
  private val orderStream = ValrOrderStream(client, orders)
  private val transactions = ValrAccountTransactions(client)
  private val leverage = ValrLeverageSettings(client)

  override val host =
      Host(
          id = VALR_ID,
          providerId = VALR_ID,
          kind = HostKind.Exchange,
          capabilities = CAPABILITIES,
          supportedInstrumentTypes = VALR_INSTRUMENT_TYPES,
          supportedCredentialTypes = listOf(CredentialType.API_KEY),
          venueIds = listOf(VALR_ID),
      )

  override suspend fun refreshMarkets(maxAge: Duration) = markets.refresh(maxAge)

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<Market> =
      markets.list(query, cursor)

  override suspend fun getMarket(instrument: Instrument): Market = markets.get(instrument)

  override suspend fun listWallets(
      credential: Credential,
      query: WalletsQuery,
      cursor: String?,
  ): Page<Wallet> {
    val account = apiKey(credential)
    host.capabilities.requireWalletGroups(query)
    requireNoCursor(cursor)
    return Page(portfolio.wallets(account))
  }

  override suspend fun listOpenPositions(
      credential: Credential,
      cursor: String?,
  ): Page<MarketPosition> {
    val account = apiKey(credential)
    requireNoCursor(cursor)
    return Page(portfolio.openPositions(account))
  }

  override suspend fun listMarginStates(
      credential: Credential,
      cursor: String?
  ): Page<MarginState> {
    val account = apiKey(credential)
    requireNoCursor(cursor)
    return Page(portfolio.marginStates(account))
  }

  override suspend fun getMarketState(credential: Credential, instrument: Instrument): MarketState {
    val account = apiKey(credential)
    listed(instrument)
    return portfolio.marketState(account, instrument)
  }

  override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order {
    val account = apiKey(credential)
    CAPABILITIES.requireGetOrder(order)
    listed(order.instrument())
    return this.orders.get(account, order)
  }

  override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> {
    val account = apiKey(credential)
    CAPABILITIES.requireGetOrders(orders)
    listed(orders.instrument())
    return this.orders.getSeveral(account, orders)
  }

  override suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> {
    val account = apiKey(credential)
    CAPABILITIES.requireListOpenOrders(scope)
    listed(scope.instrument())
    return orders.listOpen(account, scope, cursor)
  }

  override suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> {
    val account = apiKey(credential)
    CAPABILITIES.requireListClosedOrders(query)
    listed(query.scope.instrument())
    return orders.listClosed(account, query, cursor)
  }

  override suspend fun listFills(
      credential: Credential,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> {
    val account = apiKey(credential)
    CAPABILITIES.requireListFills(query)
    listed(query.instrument())
    return orders.listFills(account, query, cursor)
  }

  override suspend fun listTransactions(
      credential: Credential,
      cursor: String?
  ): Page<Transaction> {
    val account = apiKey(credential)
    CAPABILITIES.requireListTransactions()
    return transactions.list(account, cursor)
  }

  override suspend fun getMarketLeverage(
      credential: Credential,
      instrument: Instrument,
  ): MarketLeverageSetting {
    val account = apiKey(credential)
    CAPABILITIES.requireGetMarketLeverage(listed(instrument))
    return leverage.get(account, instrument)
  }

  override suspend fun getMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
  ): PositionMode {
    apiKey(credential)
    notSupported("VALR has no position mode to read")
  }

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order {
    val account = apiKey(credential)
    CAPABILITIES.requireSubmitOrder(order)
    listed(order.instrument)
    return orders.submit(account, order)
  }

  override suspend fun cancelOrder(credential: Credential, order: OrderIdentifier) {
    val account = apiKey(credential)
    CAPABILITIES.requireCancelOrder(order)
    listed(order.instrument())
    orders.cancel(account, order)
  }

  override suspend fun cancelOrders(
      credential: Credential,
      orders: OrderIdentifiers,
  ): List<CancelResult> {
    val account = apiKey(credential)
    CAPABILITIES.requireCancelOrders(orders)
    listed(orders.instrument())
    return this.orders.cancelSeveral(account, orders)
  }

  override suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope) {
    val account = apiKey(credential)
    CAPABILITIES.requireCancelAllOrders(scope)
    listed(scope.instrument())
    orders.cancelAll(account, scope)
  }

  override suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting {
    val account = apiKey(credential)
    CAPABILITIES.requireSetMarketLeverage(listed(instrument), leverage)
    return this.leverage.set(account, instrument, leverage)
  }

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode {
    apiKey(credential)
    notSupported("VALR has no position mode to set")
  }

  /**
   * The credential is checked when this function is called. VALR is called only when the stream is
   * collected.
   */
  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> {
    val account = apiKey(credential)
    CAPABILITIES.requireSubscribeToOrders()
    return orderStream.subscribe(account)
  }

  /**
   * The credential is checked when this function is called. VALR is called only when the stream is
   * collected.
   */
  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> {
    val account = apiKey(credential)
    CAPABILITIES.requireSubscribeToTransactions()
    return transactions.subscribe(account)
  }

  /**
   * The credential as an API key, which VALR's client needs. Any other kind is refused before any
   * call.
   */
  private fun apiKey(credential: Credential): Credential.ApiKey = host.requireApiKey(credential)

  /**
   * Looks up the market of a call in the catalogue, before anything is sent to VALR. An instrument
   * of a kind that this host does not have is refused as not supported. A market that the host does
   * not list is refused as not found.
   */
  private fun listed(instrument: Instrument): Market = markets.get(instrument.onValr())

  /** The same check as [listed], for a call where the market is optional. */
  @JvmName("listedOrNone")
  private fun listed(instrument: Instrument?) {
    if (instrument != null) listed(instrument)
  }

  private companion object {
    val NOT = CursorQueryCapability.NOT_SUPPORTED

    /** VALR lists orders, fills and transactions newest first. */
    val NEWEST_FIRST = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

    /**
     * Declares only what is implemented. VALR finds an order by client order ID only within a pair,
     * so reading an order that way needs its market. Cancelling that way does not, because the pair
     * is found among the open orders. VALR does not list the fills of one order.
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
            supportsSubscribeToOrders = true,
            supportsSubscribeToTransactions = true,
            supportedTransactionTypes = ValrAccountTransactions.SUPPORTED_TYPES,
            supportedWalletGroups = emptyList(),
        )
  }
}

/** Refuses a call that the host does not support. */
private fun notSupported(why: String): Nothing = throw valrError(ErrorCodes.NOT_SUPPORTED, why)

/** The environments that VALR has, which is only production. */
val VALR_ENVIRONMENTS: Set<ProviderEnvironment> = setOf(ProviderEnvironment.PROD)

/**
 * The provider plugin for VALR. It has one host and one venue, and both are the exchange itself.
 *
 * [ValrProviderFactory] creates it for a gateway, with its settings and proxies. The setting `env`
 * can only be `prod`, because VALR has no other environment. Any other value is refused. A plugin
 * created from settings makes its own client and closes it in [close]. A plugin that is given a
 * client does not close it. Creating the plugin sends no request.
 *
 * The host and the venue are listed at once, before any market is loaded. The first
 * `refreshMarkets` call on each loads its markets. After that they are refreshed in the background
 * until the plugin is closed.
 */
class ValrProvider
private constructor(
    client: ValrClientApi,
    marketData: ValrMarketDataApi,
    private val owned: ValrClient?,
) : Provider {
  /** Creates the plugin from [settings]. An environment other than production is refused. */
  constructor(
      settings: ProviderSettings,
      proxies: ProxySelector? = null,
  ) : this(
      // Read before the client is created, so that a refusal leaves nothing open.
      ProviderEnvironment.from(settings, "VALR", VALR_ENVIRONMENTS).let {
        ValrClient(proxies = proxies)
      })

  constructor(client: ValrClientApi, marketData: ValrMarketDataApi) : this(client, marketData, null)

  private constructor(owned: ValrClient) : this(owned, owned, owned)

  override val target = ProviderTarget(VALR_ID, ProviderEnvironment.PROD)

  private val hostMarkets = MarketCatalogue(load = ValrMarkets(client)::load)
  private val venueMarkets = VenueMarketCatalogue(load = ValrVenueMarkets(marketData)::load)
  private val host = ValrExecutionHost(client, hostMarkets)
  private val venue = ValrExecutionVenue(marketData, venueMarkets)

  override suspend fun hosts(): List<ExecutionHost> = listOf(host)

  override suspend fun venues(): List<ExecutionVenue> = listOf(venue)

  override fun close() {
    hostMarkets.close()
    venueMarkets.close()
    owned?.close()
  }
}

/** The factory through which a gateway finds the VALR plugin. */
class ValrProviderFactory : ProviderFactory {
  override val providerId = VALR_ID

  override fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider =
      ValrProvider(settings, proxies)
}
