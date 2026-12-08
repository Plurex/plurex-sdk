package io.plurex.sdk.execution.contract

import io.grpc.Channel
import io.grpc.ClientInterceptor
import io.grpc.Metadata
import io.grpc.StatusException
import io.grpc.stub.MetadataUtils
import io.plurex.sdk.execution.*
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.GetMarketLeverageRequest
import io.plurex.sdk.execution.hosts.v1.GetMarketPositionModeRequest
import io.plurex.sdk.execution.hosts.v1.GetMarketRequest
import io.plurex.sdk.execution.hosts.v1.GetMarketStateRequest
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.ListHostsRequest
import io.plurex.sdk.execution.hosts.v1.ListMarginStatesRequest
import io.plurex.sdk.execution.hosts.v1.ListOpenPositionsRequest
import io.plurex.sdk.execution.hosts.v1.ListTransactionsRequest
import io.plurex.sdk.execution.hosts.v1.ListWalletsRequest
import io.plurex.sdk.execution.hosts.v1.Market as MarketP
import io.plurex.sdk.execution.hosts.v1.SetMarketLeverageRequest
import io.plurex.sdk.execution.hosts.v1.SetMarketPositionModeRequest
import io.plurex.sdk.execution.hosts.v1.SubmitOrderRequest
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersRequest
import io.plurex.sdk.execution.hosts.v1.SubscribeToTransactionsRequest
import io.plurex.sdk.paper.v1.DepositRequest
import io.plurex.sdk.paper.v1.GetFeeRatesRequest
import io.plurex.sdk.paper.v1.GetFeeSettingsRequest
import io.plurex.sdk.paper.v1.PaperAccountServiceGrpcKt.PaperAccountServiceCoroutineStub
import io.plurex.sdk.paper.v1.SetFeeTierRequest
import io.plurex.sdk.paper.v1.WithdrawRequest
import java.math.BigDecimal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The gRPC metadata entry that carries a call's credential, as a serialized
 * `plurex.execution.hosts.v1.Credential`.
 */
val CREDENTIAL_METADATA: Metadata.Key<ByteArray> =
    Metadata.Key.of("plurex-credential-bin", Metadata.BINARY_BYTE_MARSHALLER)

/**
 * A host that is served somewhere else, reached over the contract: each of its functions makes the
 * contract's call of the same name on [channel], which you own and close. [host] is the host this
 * stands in for, as its server describes it.
 *
 * A call's credential is sent in the call's metadata, never in a message. A credential for a
 * provider other than [host]'s, or of a kind [host] does not accept, is refused here with
 * [ErrorCodes.INVALID_CREDENTIAL] and is not sent. A call that fails throws
 * [ExecutionHostException] with the error its status carried. A market sent without something every
 * market must have, such as the venue it trades on or its status, is an
 * [ErrorCodes.UPSTREAM_FAILURE] error that says what is missing.
 */
class RemoteExecutionHost(channel: Channel, override val host: Host) : ExecutionHost {
  private val hosts = HostServiceCoroutineStub(channel)
  private val accounts = AccountServiceCoroutineStub(channel)

  private fun account(credential: Credential): AccountServiceCoroutineStub =
      accounts.withInterceptors(host.carrying(credential))

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<Market> = call {
    val page = hosts.listMarkets(query.toListMarketsRequest(host.id, cursor))
    Page(page.itemsList.map { read(it) }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun getMarket(instrument: Instrument): Market = call {
    hosts
        .getMarket(
            GetMarketRequest.newBuilder()
                .setHostId(host.id)
                .setInstrument(instrument.toContract())
                .build())
        .market
        .let { read(it) }
  }

  private fun read(market: MarketP): Market =
      answered("A market that the host ${host.id} lists") { market.toModel() }

  override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order = call {
    account(credential).getOrder(order.toGetOrderRequest()).order.toModel()
  }

  override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> =
      call {
        account(credential).getOrders(orders.toGetOrdersRequest()).ordersList.map { it.toModel() }
      }

  override suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> = call {
    val page = account(credential).listOpenOrders(scope.toListOpenOrdersRequest(cursor))
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> = call {
    val page = account(credential).listClosedOrders(query.toListClosedOrdersRequest(cursor))
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun listFills(
      credential: Credential,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> = call {
    val page = account(credential).listFills(query.toListFillsRequest(cursor))
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun listTransactions(
      credential: Credential,
      cursor: String?
  ): Page<Transaction> = call {
    val request = ListTransactionsRequest.newBuilder()
    cursor?.let { request.setCursor(it) }
    val page = account(credential).listTransactions(request.build())
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun listWallets(credential: Credential, cursor: String?): Page<Wallet> = call {
    val request = ListWalletsRequest.newBuilder()
    cursor?.let { request.setCursor(it) }
    val page = account(credential).listWallets(request.build())
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun listOpenPositions(
      credential: Credential,
      cursor: String?,
  ): Page<MarketPosition> = call {
    val request = ListOpenPositionsRequest.newBuilder()
    cursor?.let { request.setCursor(it) }
    val page = account(credential).listOpenPositions(request.build())
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun listMarginStates(
      credential: Credential,
      cursor: String?
  ): Page<MarginState> = call {
    val request = ListMarginStatesRequest.newBuilder()
    cursor?.let { request.setCursor(it) }
    val page = account(credential).listMarginStates(request.build())
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun getMarketState(credential: Credential, instrument: Instrument): MarketState =
      call {
        account(credential)
            .getMarketState(
                GetMarketStateRequest.newBuilder().setInstrument(instrument.toContract()).build())
            .state
            .toModel()
      }

  override suspend fun getMarketLeverage(
      credential: Credential,
      instrument: Instrument,
  ): MarketLeverageSetting = call {
    account(credential)
        .getMarketLeverage(
            GetMarketLeverageRequest.newBuilder().setInstrument(instrument.toContract()).build())
        .leverageSetting
        .toModel()
  }

  override suspend fun getMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
  ): PositionMode = call {
    account(credential)
        .getMarketPositionMode(
            GetMarketPositionModeRequest.newBuilder()
                .setInstrument(instrument.toContract())
                .build())
        .mode
        .toModel()
  }

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order = call {
    account(credential)
        .submitOrder(SubmitOrderRequest.newBuilder().setOrder(order.toContract()).build())
        .order
        .toModel()
  }

  override suspend fun cancelOrder(credential: Credential, order: OrderIdentifier) {
    call { account(credential).cancelOrder(order.toCancelOrderRequest()) }
  }

  override suspend fun cancelOrders(
      credential: Credential,
      orders: OrderIdentifiers,
  ): List<CancelResult> = call {
    account(credential).cancelOrders(orders.toCancelOrdersRequest()).resultsList.map {
      it.toModel()
    }
  }

  override suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope) {
    call { account(credential).cancelAllOrders(scope.toCancelAllOrdersRequest()) }
  }

  override suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting = call {
    account(credential)
        .setMarketLeverage(
            SetMarketLeverageRequest.newBuilder()
                .setInstrument(instrument.toContract())
                .setLeverage(leverage.text())
                .build())
        .leverageSetting
        .toModel()
  }

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode = call {
    account(credential)
        .setMarketPositionMode(
            SetMarketPositionModeRequest.newBuilder()
                .setInstrument(instrument.toContract())
                .setMode(mode.toContract())
                .build())
        .mode
        .toModel()
  }

  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> = flow {
    call {
      account(credential).subscribeToOrders(SubscribeToOrdersRequest.getDefaultInstance()).collect {
        emit(it.toModel())
      }
    }
  }

  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> =
      flow {
        call {
          account(credential)
              .subscribeToTransactions(SubscribeToTransactionsRequest.getDefaultInstance())
              .collect { emit(it.toModel()) }
        }
      }
}

/**
 * What puts [credential] in the metadata of each call on a stub. One of another provider than this
 * host's, or of a kind this does not take, throws with [ErrorCodes.INVALID_CREDENTIAL] here, and is
 * sent nowhere.
 */
internal fun Host.carrying(credential: Credential): ClientInterceptor {
  if (credential.providerId != providerId || credential.type !in supportedCredentialTypes)
      throw ExecutionHostException(
          ExecutionError(
              ErrorCodes.INVALID_CREDENTIAL,
              "The host $id takes a credential for $providerId, of a kind among " +
                  "$supportedCredentialTypes"))
  val headers = Metadata()
  headers.put(CREDENTIAL_METADATA, credential.toContract().toByteArray())
  return MetadataUtils.newAttachHeadersInterceptor(headers)
}

/**
 * A paper host that is served somewhere else: a [RemoteExecutionHost], plus the calls that only a
 * paper account has, reached over the contract `plurex.paper.v1` on the same channel and with the
 * same credential.
 */
class RemotePaperExecutionHost
private constructor(private val remote: RemoteExecutionHost, channel: Channel) :
    ExecutionHost by remote, PaperAccountHost {
  constructor(channel: Channel, host: Host) : this(RemoteExecutionHost(channel, host), channel)

  private val paper = PaperAccountServiceCoroutineStub(channel)

  private fun paper(credential: Credential): PaperAccountServiceCoroutineStub =
      paper.withInterceptors(host.carrying(credential))

  override suspend fun getFeeSettings(credential: Credential): FeeSettings = call {
    paper(credential)
        .getFeeSettings(GetFeeSettingsRequest.getDefaultInstance())
        .feeSettings
        .toModel()
  }

  override suspend fun getFeeRates(credential: Credential, instrument: Instrument): FeeRates =
      call {
        paper(credential)
            .getFeeRates(
                GetFeeRatesRequest.newBuilder().setInstrument(instrument.toContract()).build())
            .rates
            .toModel()
      }

  override suspend fun setFeeTier(credential: Credential, tier: Int): FeeSettings = call {
    paper(credential)
        .setFeeTier(SetFeeTierRequest.newBuilder().setTier(tier).build())
        .feeSettings
        .toModel()
  }

  override suspend fun deposit(credential: Credential, amount: AssetValue): Wallet = call {
    paper(credential)
        .deposit(DepositRequest.newBuilder().setAmount(amount.toContract()).build())
        .wallet
        .toModel()
  }

  override suspend fun withdraw(credential: Credential, amount: AssetValue): Wallet = call {
    paper(credential)
        .withdraw(WithdrawRequest.newBuilder().setAmount(amount.toContract()).build())
        .wallet
        .toModel()
  }
}

/** A failed call's status as what a host throws. A cancelled call stays cancelled. */
internal inline fun <T> call(make: () -> T): T =
    try {
      make()
    } catch (e: StatusException) {
      throw e.toExecutionHostException()
    }

/**
 * What a server sent, read into the model. [what] that cannot be read, as it lacks what the
 * contract requires of it, is [ErrorCodes.UPSTREAM_FAILURE], and says what is wrong with it.
 */
internal inline fun <T> answered(what: String, read: () -> T): T =
    try {
      read()
    } catch (e: IllegalArgumentException) {
      throw ExecutionHostException(
          ExecutionError(ErrorCodes.UPSTREAM_FAILURE, "$what cannot be used: ${e.message}"), e)
    }

/**
 * The hosts that a server of the contract offers, each reached over [channel], which you own and
 * close. A provider plugin whose hosts are served somewhere else is built from this. A paper host
 * is offered as a [RemotePaperExecutionHost], with the calls that only a paper account has. If a
 * host is listed without something every host must have, such as the venues its markets trade on,
 * that is an [ErrorCodes.UPSTREAM_FAILURE] error and no host at all is offered.
 */
class RemoteExecutionHostSource(private val channel: Channel) : ExecutionHostSource {
  override suspend fun hosts(): List<ExecutionHost> {
    val stub = HostServiceCoroutineStub(channel)
    val described = everyPage { cursor ->
      val request = ListHostsRequest.newBuilder()
      cursor?.let { request.setCursor(it) }
      val page = call { stub.listHosts(request.build()) }
      Page(
          page.itemsList.map {
            answered("The host ${it.id}, as the server lists it,") { it.toModel() }
          },
          page.nextCursor.takeIf { page.hasNextCursor() })
    }
    return described.map {
      if (it.kind is HostKind.Paper) RemotePaperExecutionHost(channel, it)
      else RemoteExecutionHost(channel, it)
    }
  }
}
