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
 * A gateway. It serves the contract `plurex.execution.hosts.v1` over [hosts], with
 * `plurex.paper.v1` for those that are paper hosts, and the contract `plurex.execution.venues.v1`
 * over [venues]. It also serves the standard gRPC health and reflection services. It keeps nothing
 * between calls. [added] are the services that its plugins' extensions add, which it serves
 * unchanged.
 *
 * [context] is the coroutine context that each call runs in. [log] receives the details of an
 * unexpected failure, which the client is not told. [hostsPageSize] is the number of hosts on a
 * page of `ListHosts`, and [venuesPageSize] the number of venues on a page of `ListVenues`.
 * [venueStreamBuffer] is how many messages of one venue stream are held for a client that is not
 * keeping up. If the client falls further behind, the stream ends with `SLOW_CONSUMER`.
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

  /**
   * Reports the gateway and each of its services as serving to the clients of the health service.
   */
  fun serving() =
      (SERVICES + added.map { it.serviceDescriptor.name }).forEach {
        health.setStatus(it, ServingStatus.SERVING)
      }

  /** Reports the gateway as not serving because it is shutting down. This cannot be undone. */
  fun stopping() = health.enterTerminalState()

  companion object {
    /**
     * The names that the health service always answers for: the server as a whole, and each of the
     * gateway's own services. It also answers for each service that an extension adds, by that
     * service's name.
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
     * The default number of messages that a gateway holds for one venue stream. It covers some
     * seconds of a busy book, and takes little memory for a client that keeps up.
     */
    const val VENUE_STREAM_BUFFER = 1024
  }
}
