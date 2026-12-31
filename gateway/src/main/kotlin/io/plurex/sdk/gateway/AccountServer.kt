package io.plurex.sdk.gateway

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.Message
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.plurex.sdk.common.v1.Credential as CredentialP
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.contract.CREDENTIAL_METADATA
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.contract.toModel
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.CancelAllOrdersRequest
import io.plurex.sdk.execution.hosts.v1.CancelAllOrdersResponse
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequest
import io.plurex.sdk.execution.hosts.v1.CancelOrderResponse
import io.plurex.sdk.execution.hosts.v1.CancelOrdersRequest
import io.plurex.sdk.execution.hosts.v1.CancelOrdersResponse
import io.plurex.sdk.execution.hosts.v1.GetMarketLeverageRequest
import io.plurex.sdk.execution.hosts.v1.GetMarketLeverageResponse
import io.plurex.sdk.execution.hosts.v1.GetMarketPositionModeRequest
import io.plurex.sdk.execution.hosts.v1.GetMarketPositionModeResponse
import io.plurex.sdk.execution.hosts.v1.GetMarketStateRequest
import io.plurex.sdk.execution.hosts.v1.GetMarketStateResponse
import io.plurex.sdk.execution.hosts.v1.GetOrderRequest
import io.plurex.sdk.execution.hosts.v1.GetOrderResponse
import io.plurex.sdk.execution.hosts.v1.GetOrdersRequest
import io.plurex.sdk.execution.hosts.v1.GetOrdersResponse
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersRequest
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersResponse
import io.plurex.sdk.execution.hosts.v1.ListFillsRequest
import io.plurex.sdk.execution.hosts.v1.ListFillsResponse
import io.plurex.sdk.execution.hosts.v1.ListMarginStatesRequest
import io.plurex.sdk.execution.hosts.v1.ListMarginStatesResponse
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersRequest
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersResponse
import io.plurex.sdk.execution.hosts.v1.ListOpenPositionsRequest
import io.plurex.sdk.execution.hosts.v1.ListOpenPositionsResponse
import io.plurex.sdk.execution.hosts.v1.ListTransactionsRequest
import io.plurex.sdk.execution.hosts.v1.ListTransactionsResponse
import io.plurex.sdk.execution.hosts.v1.ListWalletsRequest
import io.plurex.sdk.execution.hosts.v1.ListWalletsResponse
import io.plurex.sdk.execution.hosts.v1.SetMarketLeverageRequest
import io.plurex.sdk.execution.hosts.v1.SetMarketLeverageResponse
import io.plurex.sdk.execution.hosts.v1.SetMarketPositionModeRequest
import io.plurex.sdk.execution.hosts.v1.SetMarketPositionModeResponse
import io.plurex.sdk.execution.hosts.v1.SubmitOrderRequest
import io.plurex.sdk.execution.hosts.v1.SubmitOrderResponse
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersRequest
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse
import io.plurex.sdk.execution.hosts.v1.SubscribeToTransactionsRequest
import io.plurex.sdk.execution.hosts.v1.SubscribeToTransactionsResponse
import io.plurex.sdk.execution.hosts.v1.cancelAllOrdersResponse
import io.plurex.sdk.execution.hosts.v1.cancelOrderResponse
import io.plurex.sdk.execution.hosts.v1.cancelOrdersResponse
import io.plurex.sdk.execution.hosts.v1.getMarketLeverageResponse
import io.plurex.sdk.execution.hosts.v1.getMarketPositionModeResponse
import io.plurex.sdk.execution.hosts.v1.getMarketStateResponse
import io.plurex.sdk.execution.hosts.v1.getOrderResponse
import io.plurex.sdk.execution.hosts.v1.getOrdersResponse
import io.plurex.sdk.execution.hosts.v1.listClosedOrdersResponse
import io.plurex.sdk.execution.hosts.v1.listFillsResponse
import io.plurex.sdk.execution.hosts.v1.listMarginStatesResponse
import io.plurex.sdk.execution.hosts.v1.listOpenOrdersResponse
import io.plurex.sdk.execution.hosts.v1.listOpenPositionsResponse
import io.plurex.sdk.execution.hosts.v1.listTransactionsResponse
import io.plurex.sdk.execution.hosts.v1.listWalletsResponse
import io.plurex.sdk.execution.hosts.v1.setMarketLeverageResponse
import io.plurex.sdk.execution.hosts.v1.setMarketPositionModeResponse
import io.plurex.sdk.execution.hosts.v1.submitOrderResponse
import java.math.BigDecimal
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Takes the credential that a call sent out of the call's metadata, so that the call can be
 * admitted with it later. It does not read the credential or refuse a call, because the request
 * must be checked against its rules first.
 */
internal object SentCredential : ServerInterceptor {
  /** Every value sent under `plurex-credential-bin`. Not set when the call carries none. */
  val KEY: Context.Key<List<ByteArray>> = Context.key("plurex-credential")

  override fun <Q, R> interceptCall(
      call: ServerCall<Q, R>,
      headers: Metadata,
      next: ServerCallHandler<Q, R>,
  ): ServerCall.Listener<Q> {
    val sent = headers.getAll(CREDENTIAL_METADATA)?.toList() ?: return next.startCall(call, headers)
    return Contexts.interceptCall(Context.current().withValue(KEY, sent), call, headers, next)
  }
}

/** A call that has been admitted: the credential, and the host of the credential's provider. */
internal class Account(val host: ExecutionHost, val credential: Credential)

/**
 * The one credential that a call sent, in the contract's form. Throws with `INVALID_CREDENTIAL`
 * when there is more than one, or when it cannot be parsed or breaks the contract's rules. The
 * error never contains any part of the credential.
 */
internal fun sentCredential(sent: List<ByteArray>, rules: ContractRules): CredentialP {
  if (sent.size != 1)
      throw refusal(ErrorCodes.INVALID_CREDENTIAL, "The call carries more than one credential")
  val parsed =
      try {
        CredentialP.parseFrom(sent.single())
      } catch (e: InvalidProtocolBufferException) {
        throw unreadableCredential()
      }
  val faults = rules.broken(parsed)
  if (faults.isNotEmpty())
      throw refusal(
          ErrorCodes.INVALID_CREDENTIAL,
          "The credential breaks the contract at " +
              faults.joinToString { it.path ?: "the message" })
  return parsed
}

internal fun unreadableCredential() =
    refusal(ErrorCodes.INVALID_CREDENTIAL, "The credential cannot be read")

/**
 * Admits the call by the credential it sent. A call is refused with `INVALID_CREDENTIAL` when it
 * has no credential, when the credential cannot be read, or when its host does not take that kind.
 * When no host on this gateway takes the credentials of that provider, the call is refused with
 * `NOT_FOUND`, or with `UNAVAILABLE` while a plugin has yet to list its hosts. A refused call never
 * reaches a host, and the error never contains any part of the credential.
 */
internal fun admit(hosts: GatewayHosts, rules: ContractRules): Account {
  val sent = SentCredential.KEY.get()
  if (sent == null) throw refusal(ErrorCodes.INVALID_CREDENTIAL, "The call carries no credential")
  val parsed = sentCredential(sent, rules)
  val host =
      hosts.required(
          "The credential names a provider that has no host on this gateway",
          "The credential names a provider that has no host listed on this gateway yet.") {
            ofProvider(parsed.providerId)
          }
  val credential =
      try {
        parsed.toModel()
      } catch (e: IllegalArgumentException) {
        throw unreadableCredential()
      }
  if (credential.type !in host.described.supportedCredentialTypes)
      throw refusal(
          ErrorCodes.INVALID_CREDENTIAL,
          "The host ${host.described.id} does not accept this kind of credential")
  return Account(host.execution, credential)
}

/**
 * Serves `AccountService`. A credential names its provider, and each call goes only to the host
 * that takes that provider's credentials. The credential is held for the length of the call and is
 * not stored anywhere.
 */
internal class AccountServer(
    private val hosts: GatewayHosts,
    private val rules: ContractRules,
    private val log: (String) -> Unit,
    context: CoroutineContext,
) : AccountServiceCoroutineImplBase(context) {

  /**
   * Serves one call on an account. It checks the request's rules, reads the credential and finds
   * the host. The host's answer is passed on unchanged.
   */
  private inline fun <R : Message> onAccount(
      call: String,
      request: Message,
      ask: Account.() -> R,
  ): R =
      serving(call, log) {
        rules.request(request)
        val account = admit(hosts, rules)
        try {
          account.ask()
        } catch (e: ExecutionHostException) {
          throw e.without(account.credential)
        }
      }

  /**
   * Serves one stream of an account. It passes on the host's stream until the client stops
   * following it, and then stops following the host's. If the host's stream fails, the client gets
   * that error. If the host's stream ends without an error, the client gets `UNAVAILABLE`.
   */
  private fun <M, R : Message> following(
      call: String,
      request: Message,
      follow: Account.() -> Flow<M>,
      convert: (M) -> R,
  ): Flow<R> = flow {
    serving(call, log) {
      rules.request(request)
      val account = admit(hosts, rules)
      try {
        account.follow().collect { emit(convert(it)) }
      } catch (e: ExecutionHostException) {
        throw e.without(account.credential)
      }
      throw refusal(ErrorCodes.UNAVAILABLE, "The host's stream ended")
    }
  }

  override suspend fun getOrder(request: GetOrderRequest): GetOrderResponse =
      onAccount("GetOrder", request) {
        val order = read { request.toModel() }
        getOrderResponse { this.order = host.getOrder(credential, order).toContract() }
      }

  override suspend fun getOrders(request: GetOrdersRequest): GetOrdersResponse =
      onAccount("GetOrders", request) {
        val named = read { request.toModel() }
        getOrdersResponse { orders += host.getOrders(credential, named).map { it.toContract() } }
      }

  override suspend fun listOpenOrders(request: ListOpenOrdersRequest): ListOpenOrdersResponse =
      onAccount("ListOpenOrders", request) {
        val scope = read { request.toModel() }
        val page =
            host.listOpenOrders(credential, scope, request.cursor.takeIf { request.hasCursor() })
        listOpenOrdersResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listClosedOrders(
      request: ListClosedOrdersRequest
  ): ListClosedOrdersResponse =
      onAccount("ListClosedOrders", request) {
        val query = read { request.toModel() }
        val page =
            host.listClosedOrders(credential, query, request.cursor.takeIf { request.hasCursor() })
        listClosedOrdersResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listFills(request: ListFillsRequest): ListFillsResponse =
      onAccount("ListFills", request) {
        val query = read { request.toModel() }
        val page = host.listFills(credential, query, request.cursor.takeIf { request.hasCursor() })
        listFillsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listTransactions(
      request: ListTransactionsRequest
  ): ListTransactionsResponse =
      onAccount("ListTransactions", request) {
        val page = host.listTransactions(credential, request.cursor.takeIf { request.hasCursor() })
        listTransactionsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listWallets(request: ListWalletsRequest): ListWalletsResponse =
      onAccount("ListWallets", request) {
        val page = host.listWallets(credential, request.cursor.takeIf { request.hasCursor() })
        listWalletsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listOpenPositions(
      request: ListOpenPositionsRequest
  ): ListOpenPositionsResponse =
      onAccount("ListOpenPositions", request) {
        val page = host.listOpenPositions(credential, request.cursor.takeIf { request.hasCursor() })
        listOpenPositionsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listMarginStates(
      request: ListMarginStatesRequest
  ): ListMarginStatesResponse =
      onAccount("ListMarginStates", request) {
        val page = host.listMarginStates(credential, request.cursor.takeIf { request.hasCursor() })
        listMarginStatesResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun getMarketState(request: GetMarketStateRequest): GetMarketStateResponse =
      onAccount("GetMarketState", request) {
        val instrument = read { request.instrument.toModel() }
        getMarketStateResponse { state = host.getMarketState(credential, instrument).toContract() }
      }

  override suspend fun getMarketLeverage(
      request: GetMarketLeverageRequest
  ): GetMarketLeverageResponse =
      onAccount("GetMarketLeverage", request) {
        val instrument = read { request.instrument.toModel() }
        getMarketLeverageResponse {
          leverageSetting = host.getMarketLeverage(credential, instrument).toContract()
        }
      }

  override suspend fun getMarketPositionMode(
      request: GetMarketPositionModeRequest
  ): GetMarketPositionModeResponse =
      onAccount("GetMarketPositionMode", request) {
        val instrument = read { request.instrument.toModel() }
        getMarketPositionModeResponse {
          mode = host.getMarketPositionMode(credential, instrument).toContract()
        }
      }

  override suspend fun submitOrder(request: SubmitOrderRequest): SubmitOrderResponse =
      onAccount("SubmitOrder", request) {
        val order = read { request.order.toModel() }
        submitOrderResponse { this.order = host.submitOrder(credential, order).toContract() }
      }

  override suspend fun cancelOrder(request: CancelOrderRequest): CancelOrderResponse =
      onAccount("CancelOrder", request) {
        val order = read { request.toModel() }
        host.cancelOrder(credential, order)
        cancelOrderResponse {}
      }

  override suspend fun cancelOrders(request: CancelOrdersRequest): CancelOrdersResponse =
      onAccount("CancelOrders", request) {
        val named = read { request.toModel() }
        cancelOrdersResponse {
          results += host.cancelOrders(credential, named).map { it.toContract() }
        }
      }

  override suspend fun cancelAllOrders(request: CancelAllOrdersRequest): CancelAllOrdersResponse =
      onAccount("CancelAllOrders", request) {
        val scope = read { request.toModel() }
        host.cancelAllOrders(credential, scope)
        cancelAllOrdersResponse {}
      }

  override suspend fun setMarketLeverage(
      request: SetMarketLeverageRequest
  ): SetMarketLeverageResponse =
      onAccount("SetMarketLeverage", request) {
        val instrument = read { request.instrument.toModel() }
        val leverage = read { BigDecimal(request.leverage) }
        setMarketLeverageResponse {
          leverageSetting = host.setMarketLeverage(credential, instrument, leverage).toContract()
        }
      }

  override suspend fun setMarketPositionMode(
      request: SetMarketPositionModeRequest
  ): SetMarketPositionModeResponse =
      onAccount("SetMarketPositionMode", request) {
        val instrument = read { request.instrument.toModel() }
        val mode = read { request.mode.toModel() }
        setMarketPositionModeResponse {
          this.mode = host.setMarketPositionMode(credential, instrument, mode).toContract()
        }
      }

  override fun subscribeToOrders(
      request: SubscribeToOrdersRequest
  ): Flow<SubscribeToOrdersResponse> =
      following("SubscribeToOrders", request, { host.subscribeToOrders(credential) }) {
        it.toContract()
      }

  override fun subscribeToTransactions(
      request: SubscribeToTransactionsRequest
  ): Flow<SubscribeToTransactionsResponse> =
      following("SubscribeToTransactions", request, { host.subscribeToTransactions(credential) }) {
        it.toContract()
      }
}

/**
 * This error with the credential's secret and passphrase removed from its text. A host must not put
 * either in an error. If one does, this stops them from leaving the gateway.
 */
internal fun ExecutionHostException.without(credential: Credential): ExecutionHostException {
  val secrets = listOfNotNull(credential.secret, (credential as? Credential.ApiKey)?.passphrase)
  fun String.struck(): String = secrets.fold(this) { text, secret -> text.replace(secret, "***") }
  val struck =
      ExecutionError(
          code = error.code,
          message = error.message.struck(),
          nativeCode = error.nativeCode?.struck(),
          nativeDescription = error.nativeDescription?.struck(),
          issues =
              error.issues.map { ExecutionError.Issue(it.path?.struck(), it.message.struck()) },
      )
  return if (struck == error) this else ExecutionHostException(struck)
}
