package io.plurex.sdk.execution.contract

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isSameAs
import io.plurex.sdk.conformance.CheckResult
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketStatus
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.WalletsQuery
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Tests the host that checks another host's answers against the contract's rules. An answer that
 * breaks a rule is caught, on a call and on a stream, and the error names the call, the path and
 * the rule. An answer that keeps every rule is passed on unchanged, and so is anything the host
 * throws.
 */
class ContractCheckingExecutionHostTest {
  /** The exchange in memory. When a test sets an answer, it gives that one instead of its own. */
  private class Scripted(val fake: FakeExecutionHost = FakeExecutionHost()) :
      ExecutionHost by fake {
    var described: Host = fake.host
    var order: (() -> Order)? = null
    var orders: List<Order>? = null
    var wallets: Page<Wallet>? = null
    var market: Market? = null
    var orderStream: Flow<OrderStreamMessage>? = null
    var transactionStream: Flow<TransactionStreamMessage>? = null

    override val host: Host
      get() = described

    override suspend fun getMarket(instrument: Instrument): Market =
        market ?: fake.getMarket(instrument)

    override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order =
        this.order?.invoke() ?: fake.getOrder(credential, order)

    override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> =
        this.orders ?: fake.getOrders(credential, orders)

    override suspend fun listWallets(
        credential: Credential,
        query: WalletsQuery,
        cursor: String?,
    ): Page<Wallet> = wallets ?: fake.listWallets(credential, query, cursor)

    override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> =
        orderStream ?: fake.subscribeToOrders(credential)

    override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> =
        transactionStream ?: fake.subscribeToTransactions(credential)
  }

  private val scripted = Scripted()
  private val account = scripted.fake.account
  private val testObj = ContractCheckingExecutionHost(scripted)

  private val spot = FakeExecutionHost.SPOT
  private val byAnyId = OrderIdentifier.ById("1")
  private val restingBid =
      NewOrder(
          instrument = spot,
          side = OrderSide.BUY,
          reduceOnly = false,
          type = NewOrder.Limit(BigDecimal("0.001"), BigDecimal("50000"), LimitOrderTif.GTC, false))

  private fun order(id: String = "7", clientOrderId: String? = null) =
      Order(
          id = id,
          createdAt = Instant.fromEpochSeconds(1_700_000_000),
          side = OrderSide.BUY,
          instrument = spot,
          state = OrderState.LIVE,
          sizeTraded = BigDecimal.ZERO,
          clientOrderId = clientOrderId,
          type = Order.Limit(BigDecimal.ONE, BigDecimal.TEN))

  private fun thrownBy(call: suspend () -> Any?): Throwable? =
      runCatching { runBlocking { call() } }.exceptionOrNull()

  /**
   * The rules that the call's answer broke: the name of the call, and each rule as its path and its
   * ID.
   */
  private fun caught(call: suspend () -> Any?): Pair<String, List<String>>? =
      (thrownBy(call) as? AnswerBreaksContract)?.let { breach ->
        breach.call to breach.broken.map { "${it.path}: ${it.ruleId}" }
      }

  @Test
  fun `an answer that keeps the rules is passed on as the host gave it`() = runBlocking {
    val fake = scripted.fake

    assertThat(testObj.host).isSameAs(fake.host)
    assertThat(testObj.listMarkets()).isEqualTo(fake.listMarkets())
    assertThat(testObj.getMarket(spot)).isSameAs(fake.getMarket(spot))
    assertThat(testObj.listWallets(account)).isEqualTo(fake.listWallets(account))
    assertThat(testObj.listOpenPositions(account)).isEqualTo(fake.listOpenPositions(account))
    assertThat(testObj.listMarginStates(account)).isEqualTo(fake.listMarginStates(account))
    assertThat(testObj.getMarketState(account, spot)).isEqualTo(fake.getMarketState(account, spot))
    assertThat(testObj.listTransactions(account)).isEqualTo(fake.listTransactions(account))
    assertThat(testObj.listFills(account)).isEqualTo(fake.listFills(account))
    assertThat(testObj.listClosedOrders(account)).isEqualTo(fake.listClosedOrders(account))

    val accepted = testObj.submitOrder(account, restingBid)
    val byId = OrderIdentifier.ById(accepted.id)
    assertThat(accepted).isEqualTo(fake.getOrder(account, byId))
    assertThat(testObj.getOrder(account, byId)).isEqualTo(accepted)
    assertThat(testObj.getOrders(account, OrderIdentifiers.ByIds(listOf(accepted.id))))
        .containsExactly(accepted)
    assertThat(testObj.listOpenOrders(account).items).containsExactly(accepted)
    assertThat(testObj.subscribeToOrders(account).first())
        .isEqualTo(OrderStreamMessage.Reset(listOf(accepted)))
    assertThat(testObj.subscribeToTransactions(account).first())
        .isEqualTo(TransactionStreamMessage.Opened)
    assertThat(testObj.cancelOrders(account, OrderIdentifiers.ByIds(listOf(accepted.id))))
        .containsExactly(CancelResult.Accepted(accepted.id))
    val another = testObj.submitOrder(account, restingBid)
    testObj.cancelOrder(account, OrderIdentifier.ById(another.id))
    testObj.submitOrder(account, restingBid)
    testObj.cancelAllOrders(account)
    assertThat(fake.working()).isEqualTo(emptyList())
  }

  @Test
  fun `what the host throws is thrown as it was, from a call and from a stream`() {
    val refusal = ExecutionHostException(ExecutionError(ErrorCodes.RATE_LIMITED, "No more"))
    val bug = IllegalStateException("not the contract's")
    scripted.order = { throw refusal }
    scripted.orderStream = flow {
      emit(OrderStreamMessage.Reset(emptyList()))
      throw refusal
    }
    scripted.transactionStream = flow { throw bug }

    assertThat(thrownBy { testObj.getOrder(account, byAnyId) }).isSameAs(refusal)
    val received = mutableListOf<OrderStreamMessage>()
    assertThat(thrownBy { testObj.subscribeToOrders(account).collect { received += it } })
        .isSameAs(refusal)
    assertThat(received).containsExactly(OrderStreamMessage.Reset(emptyList()))
    assertThat(thrownBy { testObj.subscribeToTransactions(account).toList() }).isSameAs(bug)
    // The fake host's own refusal of an order that it does not have.
    scripted.order = null
    val notFound = thrownBy { testObj.getOrder(account, OrderIdentifier.ById("999")) }
    assertThat((notFound as ExecutionHostException).error.code)
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `an answer to a call that breaks a rule is caught, with its call, its path and the rule`() {
    // A required field that is blank.
    scripted.order = { order(id = "") }
    assertThat(caught { testObj.getOrder(account, byAnyId) })
        .isEqualTo("GetOrder" to listOf("order.id: required"))

    // A field that can be absent but must not be empty. In a list, the path names the item.
    scripted.orders = listOf(order(), order(clientOrderId = ""))
    assertThat(caught { testObj.getOrders(account, OrderIdentifiers.ByIds(listOf("7"))) })
        .isEqualTo("GetOrders" to listOf("orders[1].client_order_id: string.min_len"))

    // A string that is not in the form the contract requires.
    scripted.order = { order().copy(instrument = Instrument.Spot("btc", "USDT")) }
    assertThat(caught { testObj.getOrder(account, byAnyId) })
        .isEqualTo("GetOrder" to listOf("order.instrument.base: string.asset_name"))

    // When one answer has two faults, both are named: here, a blank asset and an empty cursor.
    scripted.wallets =
        Page(
            listOf(Wallet(id = "", asset = "", total = BigDecimal.ONE, available = BigDecimal.ONE)),
            nextCursor = "")
    assertThat(caught { testObj.listWallets(account) })
        .isEqualTo(
            "ListWallets" to
                listOf(
                    "items[0].id: required",
                    "items[0].asset: required",
                    "next_cursor: string.min_len"))

    // A rule about a whole message: when market orders can be sized by size, the size constraints
    // must be given.
    val spotMarket = FakeExecutionHost.SPOT_MARKET
    scripted.market =
        spotMarket.copy(
            orderTypes =
                spotMarket.orderTypes.copy(
                    market = spotMarket.orderTypes.market!!.copy(size = null)))
    assertThat(caught { testObj.getMarket(spot) })
        .isEqualTo(
            "GetMarket" to listOf("market.order_types.market: market_order.size_constraints"))

    // A status that is none of the known ones, without the host's own name for it.
    scripted.market = spotMarket.copy(status = MarketStatus.Other(""))
    assertThat(caught { testObj.getMarket(spot) })
        .isEqualTo("GetMarket" to listOf("market.status.other.native_description: required"))
  }

  @Test
  fun `a description that breaks a rule is caught, and one that keeps them is checked once`() {
    scripted.described = scripted.fake.host.copy(id = "")

    val breach = thrownBy { testObj.host } as AnswerBreaksContract
    assertThat(breach.call).isEqualTo("host")
    assertThat(breach.broken.map { "${it.path}: ${it.ruleId}" }).containsExactly("id: required")
    // The fault is caught each time the description is read, not only the first time.
    assertThat(thrownBy { testObj.host }).isNotNull()

    scripted.described = scripted.fake.host
    assertThat(testObj.host).isSameAs(scripted.fake.host)
    assertThat(testObj.host).isSameAs(scripted.fake.host)
  }

  @Test
  fun `a stream message that breaks a rule is caught, after those before it were passed on`() {
    val reset = OrderStreamMessage.Reset(listOf(order()))
    scripted.orderStream =
        flowOf(
            reset,
            OrderStreamMessage.Update(OrderChange.Rejected(nativeDescription = ""), order(id = "")),
            OrderStreamMessage.Update(OrderChange.Opened, order()))
    val posted =
        Transaction(
            id = "",
            effectiveAt = Instant.fromEpochSeconds(1_700_000_000),
            amount = AssetValue("USDT", BigDecimal.ONE),
            type = TransactionType.DEPOSIT,
            walletId = null)
    scripted.transactionStream =
        flowOf(TransactionStreamMessage.Opened, TransactionStreamMessage.Posted(posted))

    val orders = mutableListOf<OrderStreamMessage>()
    assertThat(caught { testObj.subscribeToOrders(account).collect { orders += it } })
        .isEqualTo(
            "SubscribeToOrders" to
                listOf(
                    "update.change.rejected.native_description: string.min_len",
                    "update.order.id: required"))
    assertThat(orders).containsExactly(reset)

    val transactions = mutableListOf<TransactionStreamMessage>()
    assertThat(caught { testObj.subscribeToTransactions(account).collect { transactions += it } })
        .isEqualTo("SubscribeToTransactions" to listOf("transaction.id: required"))
    assertThat(transactions).containsExactly(TransactionStreamMessage.Opened)
  }

  @Test
  fun `in a conformance run a broken answer is a failed check that says what broke, not a failed run`() {
    // When several orders are read at once, each comes back with an empty client order ID.
    val host =
        object : ExecutionHost by scripted.fake {
          override suspend fun getOrders(
              credential: Credential,
              orders: OrderIdentifiers,
          ): List<Order> =
              scripted.fake.getOrders(credential, orders).map { it.copy(clientOrderId = "") }
        }

    val report = runBlocking {
      Conformance.assess(
          ContractCheckingExecutionHost(host),
          account,
          { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) },
          ConformanceConfig(patience = 300.milliseconds, streamPatience = 300.milliseconds))
    }

    assertThat(report.fixtures.filter { it.failed }, name = report.format()).isEmpty()
    assertThat(report.failed.map { it.check.name }, name = report.format())
        .containsExactly(
            "Several orders are read at once in ${FakeExecutionHost.SPOT}",
            "Several orders are read at once in ${FakeExecutionHost.PERP}",
            "Several orders are read at once in ${FakeExecutionHost.INVERSE}")
    for (record in report.failed) {
      val breach = (record.result as CheckResult.Failed).cause as AnswerBreaksContract
      assertThat(breach.call).isEqualTo("GetOrders")
      // It does not matter which orders were read, because each has the same fault.
      assertThat(
              breach.broken.map { it.path.replace(Regex("\\[\\d+]"), "[n]") to it.ruleId }.toSet())
          .isEqualTo(setOf("orders[n].client_order_id" to "string.min_len"))
    }
    assertThat(scripted.fake.working()).isEmpty()
  }
}
