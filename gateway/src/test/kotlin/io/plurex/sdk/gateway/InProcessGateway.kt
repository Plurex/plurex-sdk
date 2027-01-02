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
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.WalletsQuery
import io.plurex.sdk.execution.contract.CREDENTIAL_METADATA
import io.plurex.sdk.execution.contract.errorDetail
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineStub
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineStub
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A source that lists the hosts it is given. */
class FixedSource(private val hosts: List<ExecutionHost>) : Provider {
  override suspend fun hosts(): List<ExecutionHost> = hosts
}

/** A source that lists the venues it is given. */
class FixedVenueSource(private val venues: List<ExecutionVenue>) : Provider {
  override suspend fun venues(): List<ExecutionVenue> = venues
}

/**
 * A source whose answer a test sets, and which counts how often it is asked. Until the test sets an
 * answer, it is not ready and throws [away].
 */
class ScriptedSource(@Volatile var away: String = "Nobody answered") : Provider {
  /** Its answer, or null while it is not ready. */
  @Volatile var answer: List<ExecutionHost>? = null
  val asked = AtomicInteger()

  override suspend fun hosts(): List<ExecutionHost> {
    asked.incrementAndGet()
    return answer ?: error(away)
  }
}

/** The same as [ScriptedSource], for venues. */
class ScriptedVenueSource(@Volatile var away: String = "Nobody answered") : Provider {
  @Volatile var answer: List<ExecutionVenue>? = null
  val asked = AtomicInteger()

  override suspend fun venues(): List<ExecutionVenue> {
    asked.incrementAndGet()
    return answer ?: error(away)
  }
}

/**
 * The waits between a gateway's attempts. Each is held until a test releases it, so that no test
 * sleeps. When sources are asked in [context], a source is asked again on the thread that releases
 * its wait. By the time [letGo] returns, the source has answered, or has failed and is waiting
 * again.
 */
class HeldWaits {
  val context = Dispatchers.Unconfined

  /** The length each wait was meant to have, in the order they began. */
  val waits = CopyOnWriteArrayList<Duration>()

  /** How many waits ended because the gateway stopped asking. */
  val cancelled = AtomicInteger()
  private val gate = Channel<Unit>()

  val wait: suspend (Duration) -> Unit = { duration ->
    waits += duration
    try {
      gate.receive()
    } catch (e: CancellationException) {
      cancelled.incrementAndGet()
      throw e
    }
  }

  /** Ends the wait that began first. Returns whether there was one. */
  fun letGo(): Boolean = gate.trySend(Unit).isSuccess

  /**
   * Ends the next wait once it has begun. Use it for a wait that begins when an attempt runs out of
   * time.
   */
  fun letGoWhenWaiting() = runBlocking { withTimeout(10_000) { gate.send(Unit) } }
}

/**
 * A gateway with [hosts] and [venues], served in this process. Every call runs on one thread,
 * because some hosts, such as the fake, can be called from only one thread. [others] are plugins
 * beside the one that offers [hosts] and [venues]. If a source of theirs is not ready, it is asked
 * again after [waits], and each attempt has [tryLimit]. The gateway waits up to [startLimit] for
 * the first answers.
 */
class InProcessGateway(
    vararg hosts: ExecutionHost,
    venues: List<ExecutionVenue> = emptyList(),
    hostsPageSize: Int = 100,
    venuesPageSize: Int = 100,
    venueStreamBuffer: Int = Gateway.VENUE_STREAM_BUFFER,
    others: List<Plugin> = emptyList(),
    waits: HeldWaits = HeldWaits(),
    tryLimit: Duration = GatewaySources.TRY_LIMIT,
    startLimit: Duration = GatewaySources.START_LIMIT,
) : AutoCloseable {
  /** What the gateway logged about unexpected failures. */
  val logged = CopyOnWriteArrayList<String>()
  private val thread = Executors.newSingleThreadExecutor()
  val dispatcher = thread.asCoroutineDispatcher()
  /**
   * What the gateway reported about sources: in [said] when one answered late, and in [warned] when
   * one was not ready.
   */
  val said = CopyOnWriteArrayList<String>()
  val warned = CopyOnWriteArrayList<String>()
  private val plugins =
      listOf(Plugin("test", listOf(FixedSource(hosts.toList()), FixedVenueSource(venues)))) + others
  private val sources =
      GatewaySources(
              plugins, said::add, warned::add, waits.context, waits.wait, tryLimit, startLimit) {
                0.0
              }
          .also { it.gather() }
  val gateway =
      Gateway(
          sources.hosts,
          sources.venues,
          dispatcher,
          logged::add,
          hostsPageSize,
          venuesPageSize,
          venueStreamBuffer)
  private val name = InProcessServerBuilder.generateName()
  private val server: Server = gateway.serveOn(InProcessServerBuilder.forName(name)).build().start()
  val channel: ManagedChannel = InProcessChannelBuilder.forName(name).build()

  init {
    sources.keepAsking()
  }

  /** The stubs as protoc generates them, without the Kotlin client. */
  val hosts = HostServiceCoroutineStub(channel)

  /** The account stub with no credential on its calls. */
  val anonymous = AccountServiceCoroutineStub(channel)

  fun account(credential: Credential): AccountServiceCoroutineStub =
      sending(credential.toContract().toByteArray())

  /** The account stub, sending each of [credentials] unchanged, even if it is not valid. */
  fun sending(vararg credentials: ByteArray): AccountServiceCoroutineStub {
    val headers = Metadata()
    credentials.forEach { headers.put(CREDENTIAL_METADATA, it) }
    return anonymous.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
  }

  /** The venue stub with no credential on its calls. */
  val venues = VenueServiceCoroutineStub(channel)

  fun venues(credential: Credential): VenueServiceCoroutineStub =
      venuesSending(credential.toContract().toByteArray())

  /** The venue stub, sending each of [credentials] unchanged, even if it is not valid. */
  fun venuesSending(vararg credentials: ByteArray): VenueServiceCoroutineStub {
    val headers = Metadata()
    credentials.forEach { headers.put(CREDENTIAL_METADATA, it) }
    return venues.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
  }

  /** Runs [read] on the thread that the hosts are called from. */
  fun <T> onHostThread(read: () -> T): T = runBlocking(dispatcher) { read() }

  override fun close() {
    sources.close()
    channel.shutdownNow()
    server.shutdownNow()
    server.awaitTermination(5, TimeUnit.SECONDS)
    thread.shutdownNow()
  }
}

/** How a call failed: its gRPC status, and the code of the error in it. */
data class Refusal(val grpc: io.grpc.Status.Code, val code: String?)

fun refusalOf(call: suspend () -> Any?): Refusal? =
    failureOf(call)?.let { Refusal(it.status.code, it.errorDetail()?.code) }

fun failureOf(call: suspend () -> Any?): StatusException? =
    runCatching { runBlocking { call() } }.exceptionOrNull() as StatusException?

/**
 * A host whose behaviour a test sets, and which records the calls that reach it. It answers the
 * three calls that a test makes: a read, a command and a stream. The fake answers the rest.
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

  /** Runs before a read or a command answers. */
  @Volatile var onCall: suspend (Credential) -> Unit = {}
  @Volatile var wallets: List<Wallet> = emptyList()
  @Volatile var orders: (Credential) -> Flow<OrderStreamMessage> = { emptyFlow() }

  override suspend fun listWallets(
      credential: Credential,
      query: WalletsQuery,
      cursor: String?,
  ): Page<Wallet> {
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
