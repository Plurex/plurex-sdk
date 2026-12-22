package io.plurex.sdk.execution

import java.math.BigDecimal
import kotlinx.coroutines.flow.Flow

/**
 * One execution host: a place where orders are executed, either an exchange or a simulation of one.
 * It has the same calls as the contract, `plurex.execution.hosts.v1`, with the same meaning.
 *
 * A call on an account takes that account's [Credential]; a host keeps no credentials. A call that
 * is refused or fails throws [ExecutionHostException]. A call the host does not support throws it
 * with [ErrorCodes.NOT_SUPPORTED]; [host] says in advance what is supported.
 *
 * Listings are paged: follow [Page.nextCursor] until it is null. Each page is read live, so the
 * pages together are not one snapshot.
 */
interface ExecutionHost {
  /**
   * The host as it describes itself: its ID, its kind, what it supports and which credentials it
   * takes.
   */
  val host: Host

  suspend fun listMarkets(
      query: MarketsQuery = MarketsQuery(),
      cursor: String? = null
  ): Page<Market>

  suspend fun getMarket(instrument: Instrument): Market

  suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order

  /** Reads several orders. An order the host does not know is left out of the result. */
  suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order>

  suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope = OrdersScope.Global,
      cursor: String? = null,
  ): Page<Order>

  suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery = ClosedOrdersQuery(OrdersScope.Global),
      cursor: String? = null,
  ): Page<Order>

  suspend fun listFills(
      credential: Credential,
      query: FillsQuery = FillsQuery.Global,
      cursor: String? = null,
  ): Page<Fill>

  suspend fun listTransactions(credential: Credential, cursor: String? = null): Page<Transaction>

  suspend fun listWallets(credential: Credential, cursor: String? = null): Page<Wallet>

  suspend fun listOpenPositions(
      credential: Credential,
      cursor: String? = null
  ): Page<MarketPosition>

  suspend fun listMarginStates(credential: Credential, cursor: String? = null): Page<MarginState>

  suspend fun getMarketState(credential: Credential, instrument: Instrument): MarketState

  suspend fun getMarketLeverage(
      credential: Credential,
      instrument: Instrument
  ): MarketLeverageSetting

  suspend fun getMarketPositionMode(credential: Credential, instrument: Instrument): PositionMode

  /**
   * Submits an order, and returns once the host has accepted or refused it. A refusal throws. An
   * acceptance returns the order as accepted, which is [OrderState.PENDING] until the host reports
   * it working.
   */
  suspend fun submitOrder(credential: Credential, order: NewOrder): Order

  /** Returns once the host has accepted the cancel. The order may still fill. */
  suspend fun cancelOrder(credential: Credential, order: OrderIdentifier)

  /** Cancels several orders, with a result for each identifier as it was given. */
  suspend fun cancelOrders(credential: Credential, orders: OrderIdentifiers): List<CancelResult>

  /**
   * Cancels every open order in scope. When it returns, the host has accepted a cancel for every
   * order that was open in scope. Throws with [ErrorCodes.CANCEL_ALL_FAILED] when any cancel
   * failed.
   */
  suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope = OrdersScope.Global)

  /**
   * Sets the account's leverage multiple in one market to [leverage], which must be above zero and
   * accepted by the market's [MarketLeverageSpec]; any other value is refused with
   * [ErrorCodes.VALIDATION_FAILED]. It never turns leverage on or off: no value means off, and
   * where a host has an off setting, it is changed at the host. While the account's setting is
   * [MarketLeverageSetting.Disabled], the call is refused with [ErrorCodes.REJECTED], and is never
   * answered with [MarketLeverageSetting.Enabled].
   */
  suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting

  suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode

  /**
   * Follows the account's orders: first a reset with the open orders, then an update for each
   * change.
   */
  fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage>

  /** Follows the postings to the account's balances: first an opened message, then each posting. */
  fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage>
}

/**
 * What a provider plugin gives the gateway: the hosts it offers. An exchange's plugin offers one
 * host; the paper plugin offers each paper host Plurex Cloud reports.
 */
interface ExecutionHostSource {
  /**
   * The hosts this provider plugin offers. The gateway asks for them when it starts, and does not
   * ask again once it has an answer.
   *
   * Answer when each host is ready to be called. A host that holds its markets in memory loads them
   * here first, with [MarketCatalogue.warmUp], so that no call has to wait for them.
   *
   * Throw an exception when the hosts cannot be listed now, for example when the provider cannot be
   * reached. The gateway then starts without them, prints the exception's message, and asks again
   * after one second, then after longer waits, up to one minute apart. When this answers, the
   * gateway adds the hosts.
   *
   * Answer or throw quickly. A gateway that starts waits up to 15 seconds for the answer before it
   * serves without these hosts. It ends a call to this that takes more than 30 seconds, and asks
   * again later. Until this answers or throws, the gateway prints nothing about this plugin.
   */
  suspend fun hosts(): List<ExecutionHost>
}
