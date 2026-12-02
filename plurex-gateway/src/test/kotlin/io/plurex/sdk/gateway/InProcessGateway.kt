package io.plurex.sdk.gateway

import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.StatusException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.MetadataUtils
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostSource
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.contract.CREDENTIAL_METADATA
import io.plurex.sdk.execution.contract.errorDetail
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineStub
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.ExecutionVenueSource
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineStub
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking

/** A source of the hosts it is given. */
class FixedSource(private val hosts: List<ExecutionHost>) : ExecutionHostSource {
  override suspend fun hosts(): List<ExecutionHost> = hosts
}

/** A source of the venues it is given. */
class FixedVenueSource(private val venues: List<ExecutionVenue>) : ExecutionVenueSource {
  override suspend fun venues(): List<ExecutionVenue> = venues
}

/**
 * A gateway over [hosts] and [venues], served in this process. Every call runs on one thread, so
 * that a host made for one thread, as the fake is, is called from one.
 */
class InProcessGateway(
    vararg hosts: ExecutionHost,
    venues: List<ExecutionVenue> = emptyList(),
    hostsPageSize: Int = 100,
    venuesPageSize: Int = 100,
    venueStreamBuffer: Int = Gateway.VENUE_STREAM_BUFFER,
) : AutoCloseable {
  /** What the gateway logged of failures nobody expected. */
  val logged = CopyOnWriteArrayList<String>()
  private val thread = Executors.newSingleThreadExecutor()
  val dispatcher = thread.asCoroutineDispatcher()
  private val plugins =
      listOf(Plugin("test", listOf(FixedSource(hosts.toList())), listOf(FixedVenueSource(venues))))
  val gateway =
      Gateway(
          runBlocking { GatewayHosts.gather(plugins) },
          runBlocking { GatewayVenues.gather(plugins) },
          dispatcher,
          logged::add,
          hostsPageSize,
          venuesPageSize,
          venueStreamBuffer)
  private val name = InProcessServerBuilder.generateName()
  private val server: Server = gateway.serveOn(InProcessServerBuilder.forName(name)).build().start()
  val channel: ManagedChannel = InProcessChannelBuilder.forName(name).build()

  /** The stubs as protoc generates them, with nothing of the Kotlin client between. */
  val hosts = HostServiceCoroutineStub(channel)

  /** The account stub with no credential on its calls. */
  val anonymous = AccountServiceCoroutineStub(channel)

  fun account(credential: Credential): AccountServiceCoroutineStub =
      sending(credential.toContract().toByteArray())

  /** The account stub sending each of [credentials] as it is, whatever it is. */
  fun sending(vararg credentials: ByteArray): AccountServiceCoroutineStub {
    val headers = Metadata()
    credentials.forEach { headers.put(CREDENTIAL_METADATA, it) }
    return anonymous.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
  }

  /** The venue stub with no credential on its calls. */
  val venues = VenueServiceCoroutineStub(channel)

  fun venues(credential: Credential): VenueServiceCoroutineStub =
      venuesSending(credential.toContract().toByteArray())

  /** The venue stub sending each of [credentials] as it is, whatever it is. */
  fun venuesSending(vararg credentials: ByteArray): VenueServiceCoroutineStub {
    val headers = Metadata()
    credentials.forEach { headers.put(CREDENTIAL_METADATA, it) }
    return venues.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
  }

  /** Runs [read] where the hosts are called from. */
  fun <T> onHostThread(read: () -> T): T = runBlocking(dispatcher) { read() }

  override fun close() {
    channel.shutdownNow()
    server.shutdownNow()
    server.awaitTermination(5, TimeUnit.SECONDS)
    thread.shutdownNow()
  }
}

/** What a call failed with: its gRPC status, and the code of the error in it. */
data class Refusal(val grpc: io.grpc.Status.Code, val code: String?)

fun refusalOf(call: suspend () -> Any?): Refusal? =
    failureOf(call)?.let { Refusal(it.status.code, it.errorDetail()?.code) }

fun failureOf(call: suspend () -> Any?): StatusException? =
    runCatching { runBlocking { call() } }.exceptionOrNull() as StatusException?

/**
 * A host that does as a test tells it, and counts what reaches it. It answers the three calls a
 * test makes, a read, a command and a stream; the rest are the fake's.
 */
class ScriptedHost(
    id: String = "scripted",
    takes: List<CredentialType> = listOf(CredentialType.API_KEY),
    kind: HostKind = HostKind.Exchange,
    private val fake: FakeExecutionHost = FakeExecutionHost(),
    provider: String = id,
) : ExecutionHost by fake {
  override val host: Host =
      fake.host.copy(id = id, providerId = provider, kind = kind, supportedCredentialTypes = takes)

  /** The credential of every call that reached the host. */
  val reached = CopyOnWriteArrayList<Credential>()

  /** What a read and a command do before they answer. */
  @Volatile var onCall: suspend (Credential) -> Unit = {}
  @Volatile var wallets: List<Wallet> = emptyList()
  @Volatile var orders: (Credential) -> Flow<OrderStreamMessage> = { emptyFlow() }

  override suspend fun listWallets(credential: Credential, cursor: String?): Page<Wallet> {
    reached += credential
    onCall(credential)
    return Page(wallets)
  }

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order {
    reached += credential
    onCall(credential)
    return fake.submitOrder(fake.account, order)
  }

  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> {
    reached += credential
    return orders(credential)
  }
}
