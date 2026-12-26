package io.plurex.sdk.gateway

import io.grpc.ServerBuilder
import io.grpc.ServerInterceptors
import io.grpc.ServerServiceDefinition
import io.grpc.health.v1.HealthCheckResponse.ServingStatus
import io.grpc.protobuf.services.HealthStatusManager
import io.grpc.protobuf.services.ProtoReflectionServiceV1
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpc
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpc
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpc
import io.plurex.sdk.paper.v1.PaperAccountServiceGrpc
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A gateway: the contract `plurex.execution.hosts.v1`, served over [hosts], with `plurex.paper.v1`
 * for those of them that are paper hosts; the contract `plurex.execution.venues.v1`, served over
 * [venues]; and the standard gRPC health and reflection services beside them. It keeps nothing
 * between calls. [added] are the services its plugins' extensions add, which it serves as they are
 * given.
 *
 * [context] is what each call runs in. [log] is given what is known of a failure nobody expected,
 * which a client is told nothing of. [hostsPageSize] is how many hosts a page of `ListHosts` has,
 * and [venuesPageSize] how many venues a page of `ListVenues`. [venueStreamBuffer] is how many
 * messages of one venue stream are held for a follower that is not keeping up, before the stream is
 * ended with `SLOW_CONSUMER`.
 */
class Gateway(
    val hosts: GatewayHosts,
    val venues: GatewayVenues = GatewayVenues(),
    context: CoroutineContext = EmptyCoroutineContext,
    log: (String) -> Unit = { System.err.println(it) },
    hostsPageSize: Int = 100,
    venuesPageSize: Int = 100,
    venueStreamBuffer: Int = VENUE_STREAM_BUFFER,
    private val added: List<ServerServiceDefinition> = emptyList(),
) {
  private val rules = ContractRules()
  private val health = HealthStatusManager()
  private val hostServer = HostServer(hosts, rules, log, hostsPageSize, context)
  private val accountServer = AccountServer(hosts, rules, log, context)
  private val paperAccountServer = PaperAccountServer(hosts, rules, log, context)
  private val venueServer =
      VenueServer(venues, rules, log, venuesPageSize, venueStreamBuffer, context)

  init {
    require(hostsPageSize > 0) { "A page has a host" }
    require(venuesPageSize > 0) { "A page has a venue" }
    require(venueStreamBuffer > 0) { "A stream's buffer holds a message" }
  }

  /** Adds the gateway's services to a server that is being built. */
  fun <B : ServerBuilder<B>> serveOn(builder: B): B =
      builder
          .addService(hostServer)
          .addService(ServerInterceptors.intercept(accountServer, SentCredential))
          .addService(ServerInterceptors.intercept(paperAccountServer, SentCredential))
          .addService(ServerInterceptors.intercept(venueServer, SentCredential))
          .addService(health.healthService)
          .addService(ProtoReflectionServiceV1.newInstance())
          .also { added.forEach(it::addService) }

  /** Reports the gateway and each of its services as serving, to whoever checks its health. */
  fun serving() =
      (SERVICES + added.map { it.serviceDescriptor.name }).forEach {
        health.setStatus(it, ServingStatus.SERVING)
      }

  /** Reports the gateway as not serving, for good: it is shutting down. */
  fun stopping() = health.enterTerminalState()

  companion object {
    /**
     * What the health service answers for whatever a gateway's plugins add: the server as a whole,
     * and each of the gateway's own services by name. A service an extension adds is answered for
     * by its own name too.
     */
    val SERVICES: List<String> =
        listOf(
            HealthStatusManager.SERVICE_NAME_ALL_SERVICES,
            HostServiceGrpc.SERVICE_NAME,
            AccountServiceGrpc.SERVICE_NAME,
            PaperAccountServiceGrpc.SERVICE_NAME,
            VenueServiceGrpc.SERVICE_NAME,
        )

    /**
     * How many messages of one venue stream a gateway holds for its follower unless told otherwise:
     * some seconds of a busy book, and little memory for a stream that is kept up with.
     */
    const val VENUE_STREAM_BUFFER = 1024
  }
}
