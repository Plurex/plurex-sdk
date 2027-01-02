package io.plurex.sdk.provider.bybit

import io.plurex.sdk.execution.CancelAllOrdersCapabilities
import io.plurex.sdk.execution.CancelOrderCapabilities
import io.plurex.sdk.execution.CancelOrdersCapabilities
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.ExecutionHost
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
import io.plurex.sdk.execution.requireGetMarketPositionMode
import io.plurex.sdk.execution.requireGetOrder
import io.plurex.sdk.execution.requireGetOrders
import io.plurex.sdk.execution.requireListClosedOrders
import io.plurex.sdk.execution.requireListFills
import io.plurex.sdk.execution.requireListOpenOrders
import io.plurex.sdk.execution.requireListTransactions
import io.plurex.sdk.execution.requireNoCursor
import io.plurex.sdk.execution.requireSetMarketLeverage
import io.plurex.sdk.execution.requireSetMarketPositionMode
import io.plurex.sdk.execution.requireSubmitOrder
import io.plurex.sdk.execution.requireSubscribeToOrders
import io.plurex.sdk.execution.requireSubscribeToTransactions
import io.plurex.sdk.execution.requireWalletGroups
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.VenueMarketCatalogue
import io.plurex.sdk.provider.bybit.client.BybitEnv
import io.plurex.sdk.provider.bybit.client.BybitV5Client
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.host.account.BYBIT_TRANSACTION_TYPES
import io.plurex.sdk.provider.bybit.host.account.BybitOrderStream
import io.plurex.sdk.provider.bybit.host.account.BybitTransactions
import io.plurex.sdk.provider.bybit.host.markets.BybitMarkets
import io.plurex.sdk.provider.bybit.host.orders.BybitOrders
import io.plurex.sdk.provider.bybit.host.orders.category
import io.plurex.sdk.provider.bybit.host.portfolio.BybitPortfolio
import io.plurex.sdk.provider.bybit.host.settings.BybitSettings
import io.plurex.sdk.provider.bybit.venue.BybitVenueMarkets
import java.math.BigDecimal
import java.net.ProxySelector
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow

/**
 * Bybit as an execution host, over its V5 API. It covers the markets, and for an account its
 * portfolio, orders, fills, transactions, order stream, and the leverage and position mode of a
 * market. Bybit has no feed of an account's transactions, so [subscribeToTransactions] is refused
 * as not supported, and the host's capabilities say so.
 *
 * It reads its markets from [markets]. The caller creates that catalogue and closes it.
 */
class BybitExecutionHost(
    client: BybitV5ClientApi,
    private val markets: MarketCatalogue,
    clock: Clock = Clock.System,
) : ExecutionHost {
  private val portfolio = BybitPortfolio(client)
  private val orders = BybitOrders(client, markets, clock)
  private val settings = BybitSettings(client)
  private val transactions = BybitTransactions(client, clock)
  private val orderStream = BybitOrderStream(client, orders)

  override val host =
      Host(
          id = BYBIT_ID,
          providerId = BYBIT_ID,
          kind = HostKind.Exchange,
          capabilities = CAPABILITIES,
          supportedInstrumentTypes =
              listOf(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV),
          supportedCredentialTypes = listOf(CredentialType.API_KEY),
          venueIds = listOf(BYBIT_ID),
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
    return settings.leverage(account, instrument)
  }

  override suspend fun getMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
  ): PositionMode {
    val account = apiKey(credential)
    val market = listed(instrument)
    CAPABILITIES.requireGetMarketPositionMode(market)
    return settings.positionMode(
        account, instrument, market.settingSpecs.positionMode?.supportedModes.orEmpty())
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
    return settings.setLeverage(account, instrument, leverage)
  }

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode {
    val account = apiKey(credential)
    CAPABILITIES.requireSetMarketPositionMode(listed(instrument), mode)
    return settings.setPositionMode(account, instrument, mode)
  }

  /**
   * The credential is checked when this function is called. Bybit is called only when the stream is
   * collected.
   */
  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> {
    val account = apiKey(credential)
    CAPABILITIES.requireSubscribeToOrders()
    return orderStream.subscribe(account)
  }

  /** Always refused: Bybit has no feed of the postings to an account's balances. */
  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> {
    apiKey(credential)
    CAPABILITIES.requireSubscribeToTransactions()
    error("A transaction stream is declared and Bybit has none")
  }

  /**
   * The credential as an API key, which Bybit's client needs. Any other kind is refused before any
   * call.
   */
  private fun apiKey(credential: Credential): Credential.ApiKey = host.requireApiKey(credential)

  /**
   * Looks up the market of a call in the catalogue, before anything is sent to Bybit. An instrument
   * of a kind that this host does not have is refused as not supported. A market that the host does
   * not list is refused as not found.
   */
  private fun listed(instrument: Instrument): Market {
    instrument.category()
    return markets.get(instrument)
  }

  /** The same check as [listed], for a call where the market is optional. */
  @JvmName("listedOrNone")
  private fun listed(instrument: Instrument?) {
    if (instrument != null) listed(instrument)
  }

  private companion object {
    /** Bybit lists orders, fills and transactions newest first. */
    val NEWEST_FIRST = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

    /**
     * Everything is supported except a transaction stream, which Bybit has no feed for. A setting
     * is declared here for the whole host. The specs of each market say whether that market has the
     * setting.
     */
    val CAPABILITIES =
        HostCapabilities(
            getOrder =
                GetOrderCapabilities(
                    supportsByClientOrderId = true, supportsByClientOrderIdForInstrument = true),
            getOrders =
                GetOrdersCapabilities(
                    supportsByIds = true,
                    supportsByClientOrderIds = true,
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
                    byOrderId = NEWEST_FIRST, global = NEWEST_FIRST, byInstrument = NEWEST_FIRST),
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
            supportsGetMarketPositionMode = true,
            supportsSetMarketPositionMode = true,
            supportsSubscribeToOrders = true,
            supportsSubscribeToTransactions = false,
            supportedTransactionTypes = BYBIT_TRANSACTION_TYPES,
            supportedWalletGroups = emptyList(),
        )
  }
}

/**
 * The provider plugin for Bybit. It has one host, which is the exchange itself, and one venue,
 * which is the exchange's public market data.
 *
 * [BybitProviderFactory] creates it for a gateway, with its settings and proxies. The setting `env`
 * chooses the Bybit environment, and the default is production. A plugin created from settings
 * makes its own client and closes it in [close]. A plugin that is given clients does not close
 * them. Creating the plugin sends no request.
 *
 * The host and the venue are listed at once, before any market is loaded. The first
 * `refreshMarkets` call on each loads its markets. After that they are refreshed in the background
 * until the plugin is closed.
 */
class BybitProvider
private constructor(
    client: BybitV5ClientApi,
    marketData: BybitV5MarketDataApi,
    environment: ProviderEnvironment,
    private val owned: BybitV5Client?,
) : Provider {
  /** Creates the plugin from [settings]. An environment that Bybit does not have is refused. */
  constructor(
      settings: ProviderSettings,
      proxies: ProxySelector? = null,
  ) : this(BybitEnv.from(settings), proxies)

  constructor(
      client: BybitV5ClientApi,
      marketData: BybitV5MarketDataApi,
      environment: ProviderEnvironment = ProviderEnvironment.PROD,
  ) : this(client, marketData, environment, null)

  private constructor(
      env: BybitEnv,
      proxies: ProxySelector?,
  ) : this(BybitV5Client(env, proxies = proxies), env.environment)

  private constructor(
      owned: BybitV5Client,
      environment: ProviderEnvironment,
  ) : this(owned, owned, environment, owned)

  override val target = ProviderTarget(BYBIT_ID, environment)

  private val hostMarkets = MarketCatalogue(load = BybitMarkets(client)::load)
  private val venueMarkets = VenueMarketCatalogue(load = BybitVenueMarkets(marketData)::load)
  private val host = BybitExecutionHost(client, hostMarkets)
  private val venue = BybitExecutionVenue(marketData, venueMarkets)

  override suspend fun hosts(): List<ExecutionHost> = listOf(host)

  override suspend fun venues(): List<ExecutionVenue> = listOf(venue)

  override fun close() {
    hostMarkets.close()
    venueMarkets.close()
    owned?.close()
  }
}

/** The factory through which a gateway finds the Bybit plugin. */
class BybitProviderFactory : ProviderFactory {
  override val providerId = BYBIT_ID

  override fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider =
      BybitProvider(settings, proxies)
}
