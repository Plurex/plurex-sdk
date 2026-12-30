package io.plurex.sdk.execution.contract

import build.buf.protovalidate.Validator
import build.buf.protovalidate.ValidatorFactory
import build.buf.validate.FieldPathElement
import com.google.protobuf.Message
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.Fill
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.Instrument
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
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.hosts.v1.cancelOrdersResponse
import io.plurex.sdk.execution.hosts.v1.getMarketLeverageResponse
import io.plurex.sdk.execution.hosts.v1.getMarketPositionModeResponse
import io.plurex.sdk.execution.hosts.v1.getMarketResponse
import io.plurex.sdk.execution.hosts.v1.getMarketStateResponse
import io.plurex.sdk.execution.hosts.v1.getOrderResponse
import io.plurex.sdk.execution.hosts.v1.getOrdersResponse
import io.plurex.sdk.execution.hosts.v1.listClosedOrdersResponse
import io.plurex.sdk.execution.hosts.v1.listFillsResponse
import io.plurex.sdk.execution.hosts.v1.listMarginStatesResponse
import io.plurex.sdk.execution.hosts.v1.listMarketsResponse
import io.plurex.sdk.execution.hosts.v1.listOpenOrdersResponse
import io.plurex.sdk.execution.hosts.v1.listOpenPositionsResponse
import io.plurex.sdk.execution.hosts.v1.listTransactionsResponse
import io.plurex.sdk.execution.hosts.v1.listWalletsResponse
import io.plurex.sdk.execution.hosts.v1.setMarketLeverageResponse
import io.plurex.sdk.execution.hosts.v1.setMarketPositionModeResponse
import io.plurex.sdk.execution.hosts.v1.submitOrderResponse
import java.math.BigDecimal
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach

/** One rule of the contract an answer breaks: where, which rule by its ID, and the rule's words. */
data class BrokenRule(val path: String, val ruleId: String, val message: String) {
  override fun toString(): String = "${path.ifEmpty { "the message" }}: $message [$ruleId]"
}

/**
 * An answer of a host or a venue that breaks the contract's rules: the [call] it answered, by the
 * contract's name for it, and each rule [broken], with the path of its field in the call's
 * response.
 *
 * It is no [io.plurex.sdk.execution.ExecutionHostException], so nothing takes it for a refusal by
 * whoever answered: a conformance run reports it as a failed check, with what it says.
 */
class AnswerBreaksContract(
    val call: String,
    val broken: List<BrokenRule>,
    answerer: String = "host",
) :
    RuntimeException(
        "The $answerer's answer to $call breaks the contract: ${broken.joinToString("; ")}")

/**
 * Holds [answer], the response to [call] as a gateway would send it, to the contract's rules.
 * Throws [AnswerBreaksContract] for the [answerer], a host or a venue, when it breaks one.
 */
internal fun Validator.hold(answerer: String, call: String, answer: Message) {
  val broken =
      validate(answer).violations.map { violation ->
        val proto = violation.toProto()
        BrokenRule(
            proto.field.elementsList.joinToString(".") { it.written() },
            proto.ruleId,
            proto.message)
      }
  if (broken.isNotEmpty()) throw AnswerBreaksContract(call, broken, answerer)
}

/** A step of a path as it is written: the field, and which of its items or entries. */
private fun FieldPathElement.written(): String =
    fieldName +
        when (subscriptCase) {
          FieldPathElement.SubscriptCase.INDEX -> "[$index]"
          FieldPathElement.SubscriptCase.STRING_KEY -> "[\"$stringKey\"]"
          FieldPathElement.SubscriptCase.INT_KEY -> "[$intKey]"
          FieldPathElement.SubscriptCase.UINT_KEY -> "[$uintKey]"
          FieldPathElement.SubscriptCase.BOOL_KEY -> "[$boolKey]"
          FieldPathElement.SubscriptCase.SUBSCRIPT_NOT_SET,
          null -> ""
        }

/**
 * A host that holds every answer of [wrapped] to the contract's rules, for a test: each answer and
 * each stream message is converted to the contract's message, as a gateway converts it, and
 * validated with protovalidate. [host] and the markets are held to them as well. One that breaks a
 * rule throws [AnswerBreaksContract].
 *
 * It changes nothing: an answer that keeps the rules is returned as [wrapped] gave it, and what
 * [wrapped] throws is thrown as it was. A gateway does not check a host's answers while it serves,
 * so this is where a provider plugin's are checked: in its tests and its conformance runs.
 */
class ContractCheckingExecutionHost(
    private val wrapped: ExecutionHost,
    private val validator: Validator = ValidatorFactory.newBuilder().build(),
) : ExecutionHost {
  /** The description last found to keep the rules, so that one host is checked once. */
  @Volatile private var described: Host? = null

  override val host: Host
    get() {
      val answer = wrapped.host
      if (answer !== described) {
        check("host", answer.toContract())
        described = answer
      }
      return answer
    }

  private fun check(call: String, answer: Message) = validator.hold("host", call, answer)

  /** The answer, once the response a gateway would send it as keeps the rules. */
  private inline fun <T> T.checked(call: String, response: (T) -> Message): T {
    check(call, response(this))
    return this
  }

  override suspend fun refreshMarkets(maxAge: Duration) = wrapped.refreshMarkets(maxAge)

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<Market> =
      wrapped.listMarkets(query, cursor).checked("ListMarkets") { page ->
        listMarketsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun getMarket(instrument: Instrument): Market =
      wrapped.getMarket(instrument).checked("GetMarket") {
        getMarketResponse { market = it.toContract() }
      }

  override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order =
      wrapped.getOrder(credential, order).checked("GetOrder") {
        getOrderResponse { this.order = it.toContract() }
      }

  override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> =
      wrapped.getOrders(credential, orders).checked("GetOrders") { found ->
        getOrdersResponse { this.orders += found.map { it.toContract() } }
      }

  override suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> =
      wrapped.listOpenOrders(credential, scope, cursor).checked("ListOpenOrders") { page ->
        listOpenOrdersResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> =
      wrapped.listClosedOrders(credential, query, cursor).checked("ListClosedOrders") { page ->
        listClosedOrdersResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listFills(
      credential: Credential,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> =
      wrapped.listFills(credential, query, cursor).checked("ListFills") { page ->
        listFillsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listTransactions(
      credential: Credential,
      cursor: String?
  ): Page<Transaction> =
      wrapped.listTransactions(credential, cursor).checked("ListTransactions") { page ->
        listTransactionsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listWallets(credential: Credential, cursor: String?): Page<Wallet> =
      wrapped.listWallets(credential, cursor).checked("ListWallets") { page ->
        listWalletsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listOpenPositions(
      credential: Credential,
      cursor: String?,
  ): Page<MarketPosition> =
      wrapped.listOpenPositions(credential, cursor).checked("ListOpenPositions") { page ->
        listOpenPositionsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listMarginStates(
      credential: Credential,
      cursor: String?
  ): Page<MarginState> =
      wrapped.listMarginStates(credential, cursor).checked("ListMarginStates") { page ->
        listMarginStatesResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun getMarketState(credential: Credential, instrument: Instrument): MarketState =
      wrapped.getMarketState(credential, instrument).checked("GetMarketState") {
        getMarketStateResponse { state = it.toContract() }
      }

  override suspend fun getMarketLeverage(
      credential: Credential,
      instrument: Instrument,
  ): MarketLeverageSetting =
      wrapped.getMarketLeverage(credential, instrument).checked("GetMarketLeverage") {
        getMarketLeverageResponse { leverageSetting = it.toContract() }
      }

  override suspend fun getMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
  ): PositionMode =
      wrapped.getMarketPositionMode(credential, instrument).checked("GetMarketPositionMode") {
        getMarketPositionModeResponse { mode = it.toContract() }
      }

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order =
      wrapped.submitOrder(credential, order).checked("SubmitOrder") {
        submitOrderResponse { this.order = it.toContract() }
      }

  /** Its answer is empty, so there is nothing to hold to a rule. */
  override suspend fun cancelOrder(credential: Credential, order: OrderIdentifier) =
      wrapped.cancelOrder(credential, order)

  override suspend fun cancelOrders(
      credential: Credential,
      orders: OrderIdentifiers,
  ): List<CancelResult> =
      wrapped.cancelOrders(credential, orders).checked("CancelOrders") { results ->
        cancelOrdersResponse { this.results += results.map { it.toContract() } }
      }

  /** Its answer is empty, so there is nothing to hold to a rule. */
  override suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope) =
      wrapped.cancelAllOrders(credential, scope)

  override suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting =
      wrapped.setMarketLeverage(credential, instrument, leverage).checked("SetMarketLeverage") {
        setMarketLeverageResponse { leverageSetting = it.toContract() }
      }

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode =
      wrapped.setMarketPositionMode(credential, instrument, mode).checked("SetMarketPositionMode") {
        setMarketPositionModeResponse { this.mode = it.toContract() }
      }

  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> =
      wrapped.subscribeToOrders(credential).onEach { check("SubscribeToOrders", it.toContract()) }

  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> =
      wrapped.subscribeToTransactions(credential).onEach {
        check("SubscribeToTransactions", it.toContract())
      }
}
