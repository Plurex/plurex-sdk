package io.plurex.sdk.execution

import java.math.BigDecimal
import kotlinx.coroutines.flow.Flow

/**
 * One execution host: a place orders are executed, an exchange or a simulation of one. It has the
 * calls of the contract, `plurex.execution.hosts.v1`, with the same meaning.
 *
 * A call on an account takes that account's [Credential]. A host keeps none. A call that is refused
 * or fails throws [ExecutionHostException], and one the host does not support throws it with
 * [ErrorCodes.NOT_SUPPORTED]: [host] says beforehand what is supported.
 *
 * A listing is paged: follow [Page.nextCursor] until it is null. The pages are live reads, not one
 * snapshot.
 */
interface ExecutionHost {
  /** The host as it describes itself: its ID, its kind, and what it supports and takes. */
  val host: Host

  suspend fun listMarkets(
      query: MarketsQuery = MarketsQuery(),
      cursor: String? = null
  ): Page<Market>

  suspend fun getMarket(instrument: Instrument): Market

  suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order

  /** Reads several orders. One that is not known is left out. */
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
   * acceptance is the order as accepted, which is [OrderState.PENDING] until the host has reported
   * it working.
   */
  suspend fun submitOrder(credential: Credential, order: NewOrder): Order

  /** Returns once the host has accepted the cancel. The order may still fill. */
  suspend fun cancelOrder(credential: Credential, order: OrderIdentifier)

  /** Cancels several orders, with a result for each identifier as it was given. */
  suspend fun cancelOrders(credential: Credential, orders: OrderIdentifiers): List<CancelResult>

  /**
   * Cancels every open order in scope. Returning means the host accepted a cancel for every order
   * that was open in scope. Throws with [ErrorCodes.CANCEL_ALL_FAILED] when a cancel failed.
   */
  suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope = OrdersScope.Global)

  /**
   * Sets the multiple the account's leverage is at in one market, to a [leverage] above zero that
   * the market's [MarketLeverageSpec] accepts: any other is refused with
   * [ErrorCodes.VALIDATION_FAILED]. It never turns leverage off or on: there is no value that means
   * off, and where a host has an off it is set at the host. While the account's setting reads
   * [MarketLeverageSetting.Disabled] the set is refused with [ErrorCodes.REJECTED], and never
   * answered as [MarketLeverageSetting.Enabled].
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

  /** Follows the account's orders: a reset with the open orders, then an update for each change. */
  fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage>

  /** Follows the postings to the account's balances: opened, then each posting. */
  fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage>
}

/**
 * What a provider gives a gateway: the hosts it offers. An exchange's provider offers one; the
 * cloud's offers each paper host the cloud reports.
 */
interface ExecutionHostSource {
  suspend fun hosts(): List<ExecutionHost>
}
