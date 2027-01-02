package io.plurex.sdk.provider.binance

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
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.ListClosedOrdersCapabilities
import io.plurex.sdk.execution.ListFillsCapabilities
import io.plurex.sdk.execution.ListOpenOrdersCapabilities
import io.plurex.sdk.execution.MarginState
import io.plurex.sdk.execution.Market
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
import io.plurex.sdk.provider.binance.client.BinanceClient
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceEndpoints
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.host.account.BINANCE_TRANSACTION_TYPES
import io.plurex.sdk.provider.binance.host.account.BinanceOrderStream
import io.plurex.sdk.provider.binance.host.account.BinanceTransactions
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import io.plurex.sdk.provider.binance.host.orders.BinanceOrders
import io.plurex.sdk.provider.binance.host.orders.product
import io.plurex.sdk.provider.binance.host.portfolio.BinancePortfolio
import io.plurex.sdk.provider.binance.host.portfolio.walletGroup
import io.plurex.sdk.provider.binance.host.settings.BinanceLeverageMaximums
import io.plurex.sdk.provider.binance.host.settings.BinanceSettings
import io.plurex.sdk.provider.binance.venue.BinanceVenueMarkets
import java.math.BigDecimal
import java.net.ProxySelector
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow

/**
 * Binance as an execution host. It covers the three APIs that a Binance account trades on: spot,
 * USDⓈ-M perpetuals and COIN-M perpetuals. It provides:
 * - the markets
 * - an account's wallets, positions and margin
 * - its orders and fills, and a stream of its order updates
 * - its leverage and position mode in the futures markets
 * - the transactions of its futures wallets
 *
 * Spot, USDⓈ-M and COIN-M are separate accounts. Each has its own wallet and its own API key
 * permission. A host is therefore created for the [products] that its accounts trade, which is all
 * three by default. A listing for an account combines all of those products, and fails if any one
 * of them refuses the key.
 *
 * The capabilities declare what Binance cannot do, and the host refuses those calls as not
 * supported:
 * - Binance finds an order by client order ID, lists closed orders and lists fills only within one
 *   symbol. The host therefore offers these for one market, and not for the whole account.
 * - Binance's account streams push balance changes that cannot be matched to the entries of a
 *   listing, so there is no transaction stream.
 *
 * The host uses the same APIs as its [markets]. The caller creates that object and closes it.
 */
class BinanceExecutionHost(
    client: BinanceClientApi,
    private val markets: BinanceMarkets,
    clock: Clock = Clock.System,
) : ExecutionHost {
  private val products = markets.products
  private val settings = BinanceSettings(client)
  private val leverageMaximums = BinanceLeverageMaximums(client)
  private val portfolio = BinancePortfolio(client, markets, settings, products)
  private val orders = BinanceOrders(client, markets, products, clock)
  private val transactions = BinanceTransactions(client, markets, products, clock)
  private val orderStream = BinanceOrderStream(client, markets, orders, products)
  private val capabilities = capabilities(products)

  override val host =
      Host(
          id = BINANCE_ID,
          providerId = BINANCE_ID,
          kind = HostKind.Exchange,
          capabilities = capabilities,
          supportedInstrumentTypes =
              BinanceProduct.entries
                  .filter { it in products }
                  .map {
                    when (it) {
                      BinanceProduct.spot -> InstrumentType.SPOT
                      BinanceProduct.usdm -> InstrumentType.PERP
                      BinanceProduct.coinm -> InstrumentType.PERP_INV
                    }
                  },
          supportedCredentialTypes = listOf(CredentialType.API_KEY),
          venueIds = listOf(BINANCE_ID),
      )

  override suspend fun refreshMarkets(maxAge: Duration) = markets.refresh(maxAge)

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<Market> =
      markets.list(query, cursor).let { page ->
        page.copy(items = page.items.map(leverageMaximums::declaredOn))
      }

  override suspend fun getMarket(instrument: Instrument): Market =
      leverageMaximums.declaredOn(markets.get(instrument))

  override suspend fun listWallets(
      credential: Credential,
      query: WalletsQuery,
      cursor: String?,
  ): Page<Wallet> {
    val account = apiKey(credential)
    capabilities.requireWalletGroups(query)
    requireNoCursor(cursor)
    return Page(portfolio.wallets(account, query))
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
    val market = listed(instrument)
    leverageMaximums.read(account, instrument.product())
    return portfolio.marketState(account, market)
  }

  override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order {
    val account = apiKey(credential)
    capabilities.requireGetOrder(order)
    known(order.instrument())
    return this.orders.get(account, order)
  }

  override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> {
    val account = apiKey(credential)
    capabilities.requireGetOrders(orders)
    known(orders.instrument())
    return this.orders.getSeveral(account, orders)
  }

  override suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> {
    val account = apiKey(credential)
    capabilities.requireListOpenOrders(scope)
    known(scope.instrument())
    return orders.listOpen(account, scope, cursor)
  }

  override suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> {
    val account = apiKey(credential)
    capabilities.requireListClosedOrders(query)
    known(query.scope.instrument())
    return orders.listClosed(account, query, cursor)
  }

  override suspend fun listFills(
      credential: Credential,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> {
    val account = apiKey(credential)
    capabilities.requireListFills(query)
    known(query.instrument())
    return orders.listFills(account, query, cursor)
  }

  override suspend fun listTransactions(
      credential: Credential,
      cursor: String?
  ): Page<Transaction> {
    val account = apiKey(credential)
    capabilities.requireListTransactions()
    return transactions.list(account, cursor)
  }

  override suspend fun getMarketLeverage(
      credential: Credential,
      instrument: Instrument,
  ): MarketLeverageSetting {
    val account = apiKey(credential)
    val market = listed(instrument)
    capabilities.requireGetMarketLeverage(market)
    leverageMaximums.read(account, instrument.product())
    return settings.leverage(account, market)
  }

  override suspend fun getMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
  ): PositionMode {
    val account = apiKey(credential)
    val market = listed(instrument)
    capabilities.requireGetMarketPositionMode(market)
    return settings.positionMode(account, market)
  }

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order {
    val account = apiKey(credential)
    capabilities.requireSubmitOrder(order)
    listed(order.instrument)
    return orders.submit(account, order)
  }

  override suspend fun cancelOrder(credential: Credential, order: OrderIdentifier) {
    val account = apiKey(credential)
    capabilities.requireCancelOrder(order)
    known(order.instrument())
    orders.cancel(account, order)
  }

  override suspend fun cancelOrders(
      credential: Credential,
      orders: OrderIdentifiers,
  ): List<CancelResult> {
    val account = apiKey(credential)
    capabilities.requireCancelOrders(orders)
    known(orders.instrument())
    return this.orders.cancelSeveral(account, orders)
  }

  override suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope) {
    val account = apiKey(credential)
    capabilities.requireCancelAllOrders(scope)
    known(scope.instrument())
    orders.cancelAll(account, scope)
  }

  override suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting {
    val account = apiKey(credential)
    val market = listed(instrument)
    leverageMaximums.read(account, instrument.product())
    capabilities.requireSetMarketLeverage(leverageMaximums.declaredOn(market), leverage)
    return settings.setLeverage(account, market, leverage)
  }

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode {
    val account = apiKey(credential)
    val market = listed(instrument)
    capabilities.requireSetMarketPositionMode(market, mode)
    return settings.setPositionMode(account, market, mode)
  }

  /**
   * The credential is checked when this function is called. Binance is called only when the stream
   * is collected.
   */
  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> {
    val account = apiKey(credential)
    capabilities.requireSubscribeToOrders()
    return orderStream.subscribe(account)
  }

  /**
   * Not supported. Binance's account streams push balance changes, but give nothing that identifies
   * the matching entry in the transaction listing.
   */
  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> {
    apiKey(credential)
    capabilities.requireSubscribeToTransactions()
    error("A transaction stream is declared and Binance has none")
  }

  /**
   * Returns the API key that Binance's client needs. Any other credential is refused before Binance
   * is called.
   */
  private fun apiKey(credential: Credential): Credential.ApiKey = host.requireApiKey(credential)

  /**
   * The market of [instrument], checked against the catalogue before any call to Binance about it.
   * It fails with `NOT_SUPPORTED` if this host does not have that type of instrument, and with
   * `NOT_FOUND` if it does not list the market.
   */
  private fun listed(instrument: Instrument): Market {
    requireOfThisHost(instrument)
    return markets.get(instrument)
  }

  /**
   * Like [listed], but for calls about existing orders. Such a call may name no market, and it
   * needs only the market's name.
   */
  private fun known(instrument: Instrument?) {
    if (instrument == null) return
    requireOfThisHost(instrument)
    markets.named(instrument)
  }

  private fun requireOfThisHost(instrument: Instrument) {
    if (instrument.product() !in products)
        throw binanceError(
            ErrorCodes.NOT_SUPPORTED, "The host binance has no ${instrument.type} markets")
  }

  private companion object {
    /** The host returns Binance's listings newest first. */
    val NEWEST_FIRST = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)
    val NONE = CursorQueryCapability.NOT_SUPPORTED

    /**
     * The capabilities of a host for [products]. The leverage and position mode settings are
     * declared if the host has futures markets, and each market's own specs say whether it has
     * them. Transactions come only from the futures wallets, so a host for spot alone lists none.
     */
    fun capabilities(products: Set<BinanceProduct>): HostCapabilities {
      val futures = products.any { it != BinanceProduct.spot }
      return HostCapabilities(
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
                  global = NONE,
                  byInstrument = NEWEST_FIRST,
                  globalBefore = NONE,
                  byInstrumentBefore = NEWEST_FIRST,
                  globalAfter = NONE,
                  byInstrumentAfter = NEWEST_FIRST),
          listFills =
              ListFillsCapabilities(
                  byOrderId = NEWEST_FIRST, global = NONE, byInstrument = NEWEST_FIRST),
          listTransactions = if (futures) NEWEST_FIRST else NONE,
          submitOrder = SubmitOrderCapabilities(supportsClientOrderId = true),
          cancelOrder =
              CancelOrderCapabilities(
                  supportsByClientOrderId = false, supportsByClientOrderIdForInstrument = true),
          cancelOrders =
              CancelOrdersCapabilities(
                  supportsByIds = true,
                  supportsByClientOrderIds = false,
                  supportsByClientOrderIdsForInstrument = true),
          cancelAllOrders =
              CancelAllOrdersCapabilities(supportsGlobal = true, supportsByInstrument = true),
          supportsGetMarketLeverage = futures,
          supportsSetMarketLeverage = futures,
          supportsGetMarketPositionMode = futures,
          supportsSetMarketPositionMode = futures,
          supportsSubscribeToOrders = true,
          supportsSubscribeToTransactions = false,
          supportedTransactionTypes = if (futures) BINANCE_TRANSACTION_TYPES else emptyList(),
          supportedWalletGroups =
              BinanceProduct.entries.filter { it in products }.map { it.walletGroup },
      )
    }
  }
}

/**
 * The provider plugin for Binance. It has one host, which is the exchange itself, and one venue,
 * which is the exchange's public market data.
 *
 * A gateway creates it through [BinanceProviderFactory], with its settings and its proxies. The
 * `env` setting selects the Binance environment, and defaults to production. The `components`
 * setting selects which of the three APIs to use, and defaults to all that the environment has.
 * Creating the plugin makes no network calls.
 *
 * A plugin created from settings makes its own client, and closes it when the plugin is closed. If
 * clients are passed in, the caller must close them.
 *
 * The host and the venue are listed at once, before any markets are loaded. Each loads its markets
 * when its `refreshMarkets` is called. After that, they are refreshed in the background until the
 * plugin is closed.
 */
class BinanceProvider
private constructor(
    client: BinanceClientApi,
    marketData: BinanceMarketDataApi,
    products: Set<BinanceProduct>,
    environment: ProviderEnvironment,
    private val owned: BinanceClient?,
) : Provider {
  /**
   * Creates the plugin from [settings], which give its environment, its APIs and their addresses.
   * It throws if Binance does not have that environment, or if the environment does not have one of
   * the components.
   */
  constructor(
      settings: ProviderSettings,
      proxies: ProxySelector? = null,
  ) : this(
      // The components are read first, because reading them throws if the environment lacks one.
      BinanceProduct.from(settings),
      BinanceProduct.environment(settings),
      settings,
      proxies,
  )

  constructor(
      client: BinanceClientApi,
      marketData: BinanceMarketDataApi,
      products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
      environment: ProviderEnvironment = ProviderEnvironment.PROD,
  ) : this(client, marketData, products, environment, null)

  private constructor(
      products: Set<BinanceProduct>,
      environment: ProviderEnvironment,
      settings: ProviderSettings,
      proxies: ProxySelector?,
  ) : this(BinanceClient(BinanceEndpoints.from(settings), proxies = proxies), products, environment)

  private constructor(
      owned: BinanceClient,
      products: Set<BinanceProduct>,
      environment: ProviderEnvironment,
  ) : this(owned, owned, products, environment, owned)

  override val target =
      ProviderTarget(
          BINANCE_ID, environment, BinanceProduct.entries.filter { it in products }.map { it.name })

  private val hostMarkets = BinanceMarkets(marketData, products)
  private val venueMarkets =
      VenueMarketCatalogue(load = BinanceVenueMarkets(marketData, Clock.System, products)::load)
  private val host = BinanceExecutionHost(client, hostMarkets)
  private val venue = BinanceExecutionVenue(marketData, venueMarkets, products = products)

  override suspend fun hosts(): List<ExecutionHost> = listOf(host)

  override suspend fun venues(): List<ExecutionVenue> = listOf(venue)

  override fun close() {
    hostMarkets.close()
    venueMarkets.close()
    owned?.close()
  }
}

/** The factory through which a gateway finds the Binance plugin. */
class BinanceProviderFactory : ProviderFactory {
  override val providerId = BINANCE_ID

  override fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider =
      BinanceProvider(settings, proxies)
}
