package io.plurex.sdk.conformance

import io.plurex.sdk.execution.*
import java.math.BigDecimal
import kotlin.time.Clock
import kotlinx.coroutines.flow.Flow

/** What a [FakeExecutionHost] can be told to get wrong, to show that a check catches it. */
enum class Fault {
  KEEPS_A_CANCELLED_ORDER_OPEN,
  REJECTS_A_MISSING_ORDER,
  TAKES_ANY_SIZE,
  TAKES_ANY_CREDENTIAL,
  ANSWERS_AN_UNSUPPORTED_READ,
  LISTS_AN_UNDECLARED_INSTRUMENT_TYPE,
  CANCELS_A_CLOSED_ORDER_AGAIN,
}

/**
 * A small exchange in memory: one spot market, one account, limit orders that rest until they are
 * cancelled. It does what it declares, bar the [faults] it is given.
 */
class FakeExecutionHost(private val faults: Set<Fault> = emptySet()) : ExecutionHost {
  val account = Credential.ApiKey(ID, "key", "secret")
  val market =
      Market(
          instrument = Instrument.Spot("BTC", "USDT"),
          symbol = "BTCUSDT",
          contractDetails = ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, "BTC"),
          orderTypes =
              OrderTypes(
                  limit =
                      LimitOrderSpec(
                          price = PriceConstraints(BigDecimal("0.01")),
                          size = SizeConstraints(BigDecimal("0.0001"), BigDecimal("0.0001")),
                          value = ValueConstraints(BigDecimal("5")),
                          options =
                              LimitOrderOptionSupport(
                                  supportsReduceOnly = false,
                                  supportedTimeInForce = listOf(LimitOrderTif.GTC),
                                  supportsPostOnly = false,
                                  supportsPositionEffect = false,
                              ),
                      )),
          settingSpecs = MarketSettingSpecs(),
      )

  private val orders = linkedMapOf<String, Order>()
  private val stillListedOpen = mutableSetOf<String>()

  private val paged = CursorQueryCapability(true, CursorResultOrdering.CHRONOLOGICAL)
  private val not = CursorQueryCapability.NOT_SUPPORTED

  override val host =
      Host(
          id = ID,
          kind = HostKind.Exchange,
          capabilities =
              HostCapabilities(
                  getOrder = GetOrderCapabilities(true, false),
                  getOrders = GetOrdersCapabilities(false, false, false),
                  listOpenOrders = ListOpenOrdersCapabilities(paged, paged),
                  listClosedOrders = ListClosedOrdersCapabilities(not, paged, not, not, not, not),
                  listFills = ListFillsCapabilities(not, not, not),
                  listTransactions = not,
                  submitOrder = SubmitOrderCapabilities(true),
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
              ),
          supportedInstrumentTypes =
              if (Fault.LISTS_AN_UNDECLARED_INSTRUMENT_TYPE in faults) listOf(InstrumentType.PERP)
              else listOf(InstrumentType.SPOT),
          supportedCredentialTypes = listOf(CredentialType.API_KEY),
      )

  private fun refuse(code: String, message: String): Nothing =
      throw ExecutionHostException(ExecutionError(code, message))

  private fun notSupported(what: String): Nothing = refuse(ErrorCodes.NOT_SUPPORTED, what)

  private fun known(credential: Credential) {
    if (credential != account && Fault.TAKES_ANY_CREDENTIAL !in faults)
        refuse(ErrorCodes.CREDENTIAL_REJECTED, "No account holds this key")
  }

  private fun the(instrument: Instrument): Market =
      if (instrument == market.instrument) market
      else refuse(ErrorCodes.NOT_FOUND, "No market $instrument")

  private fun find(order: OrderIdentifier): Order {
    val found =
        when (order) {
          is OrderIdentifier.ById -> orders[order.orderId]
          is OrderIdentifier.ByClientOrderId ->
              orders.values.find { it.clientOrderId == order.clientOrderId }
          is OrderIdentifier.ByClientOrderIdForInstrument -> notSupported("By instrument")
        }
    return found
        ?: if (Fault.REJECTS_A_MISSING_ORDER in faults) refuse(ErrorCodes.REJECTED, "No")
        else refuse(ErrorCodes.ORDER_NOT_FOUND, "No such order")
  }

  /** One item a page, so that every listing has to be followed to its end. */
  private fun <T> page(items: List<T>, cursor: String?): Page<T> {
    val at = cursor?.toInt() ?: 0
    return Page(items.drop(at).take(1), (at + 1).takeIf { it < items.size }?.toString())
  }

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?) =
      page(listOf(market), cursor)

  override suspend fun getMarket(instrument: Instrument) = the(instrument)

  override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order {
    known(credential)
    return find(order)
  }

  override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> =
      if (Fault.ANSWERS_AN_UNSUPPORTED_READ in faults) emptyList() else notSupported("getOrders")

  override suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> {
    known(credential)
    return page(
        orders.values.filter { it.state == OrderState.LIVE || it.id in stillListedOpen }, cursor)
  }

  override suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> {
    known(credential)
    if (query.scope !is OrdersScope.ByInstrument || query.bound != null) notSupported("That scope")
    return Page(orders.values.filter { it.state == OrderState.CANCELLED })
  }

  override suspend fun listFills(credential: Credential, query: FillsQuery, cursor: String?) =
      notSupported("listFills")

  override suspend fun listTransactions(credential: Credential, cursor: String?) =
      notSupported("listTransactions")

  override suspend fun listWallets(credential: Credential, cursor: String?): Page<Wallet> {
    known(credential)
    return page(
        listOf(
            Wallet(asset = "USDT", total = BigDecimal("1000"), available = BigDecimal("1000")),
            Wallet(asset = "BTC", total = BigDecimal.ZERO, available = BigDecimal.ZERO),
        ),
        cursor,
    )
  }

  override suspend fun listOpenPositions(credential: Credential, cursor: String?) =
      Page<MarketPosition>(emptyList())

  override suspend fun listMarginStates(credential: Credential, cursor: String?) =
      Page<MarginState>(emptyList())

  override suspend fun getMarketState(credential: Credential, instrument: Instrument) =
      MarketState.Spot(
          the(instrument).instrument,
          base = AssetBalance(BigDecimal.ZERO),
          quote = AssetBalance(BigDecimal("1000")),
      )

  override suspend fun getMarketLeverage(credential: Credential, instrument: Instrument) =
      notSupported("getMarketLeverage")

  override suspend fun getMarketPositionMode(credential: Credential, instrument: Instrument) =
      notSupported("getMarketPositionMode")

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order {
    known(credential)
    val type = order.type as? NewOrder.Limit ?: notSupported("Only limit orders")
    val increment = the(order.instrument).orderTypes.limit.size.increment
    if (type.size.remainder(increment).signum() != 0 && Fault.TAKES_ANY_SIZE !in faults)
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.VALIDATION_FAILED,
                "The size is off the increment",
                issues = listOf(ExecutionError.Issue("order.limit.size", "not on $increment")),
            ))
    val accepted =
        Order(
            id = "${orders.size + 1}",
            createdAt = Clock.System.now(),
            side = order.side,
            instrument = order.instrument,
            state = OrderState.LIVE,
            sizeTraded = BigDecimal.ZERO,
            clientOrderId = order.clientOrderId,
            origin = OrderOrigin.User,
            reduceOnly = order.reduceOnly,
            type = Order.Limit(type.size, type.price, type.timeInForce, type.postOnly),
        )
    orders[accepted.id] = accepted
    return accepted
  }

  override suspend fun cancelOrder(credential: Credential, order: OrderIdentifier) {
    known(credential)
    if (order !is OrderIdentifier.ById) notSupported("Cancel by client order ID")
    val found = find(order)
    if (found.state != OrderState.LIVE) {
      if (Fault.CANCELS_A_CLOSED_ORDER_AGAIN in faults) return
      refuse(ErrorCodes.ORDER_ALREADY_CLOSED, "The order is ${found.state}")
    }
    orders[found.id] = found.copy(state = OrderState.CANCELLED)
    if (Fault.KEEPS_A_CANCELLED_ORDER_OPEN in faults) stillListedOpen += found.id
  }

  override suspend fun cancelOrders(credential: Credential, orders: OrderIdentifiers) =
      notSupported("cancelOrders")

  override suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope) =
      notSupported("cancelAllOrders")

  override suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ) = notSupported("setMarketLeverage")

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ) = notSupported("setMarketPositionMode")

  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> =
      notSupported("subscribeToOrders")

  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> =
      notSupported("subscribeToTransactions")

  /** The orders it holds that are still working. */
  fun working(): List<Order> = orders.values.filter { it.state == OrderState.LIVE }

  companion object {
    const val ID = "fake"
  }
}
