package io.plurex.sdk.gateway

import io.grpc.ServerBuilder
import io.grpc.ServerInterceptors
import io.grpc.health.v1.HealthCheckResponse.ServingStatus
import io.grpc.protobuf.services.HealthStatusManager
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpc
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpc
import io.plurex.sdk.paper.v1.PaperAccountServiceGrpc
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A gateway: the contract `plurex.execution.hosts.v1`, served over [hosts], with `plurex.paper.v1`
 * for those of them that are paper hosts and the standard gRPC health service beside them. It keeps
 * nothing between calls.
 *
 * [context] is what each call runs in. [log] is given what is known of a failure nobody expected,
 * which a client is told nothing of. [hostsPageSize] is how many hosts a page of `ListHosts` has.
 */
class Gateway(
    val hosts: GatewayHosts,
    context: CoroutineContext = EmptyCoroutineContext,
    log: (String) -> Unit = { System.err.println(it) },
    hostsPageSize: Int = 100,
) {
  private val rules = ContractRules()
  private val health = HealthStatusManager()
  private val hostServer = HostServer(hosts, rules, log, hostsPageSize, context)
  private val accountServer = AccountServer(hosts, rules, log, context)
  private val paperAccountServer = PaperAccountServer(hosts, rules, log, context)

  init {
    require(hostsPageSize > 0) { "A page has a host" }
  }

  /** Adds the gateway's services to a server that is being built. */
  fun <B : ServerBuilder<B>> serveOn(builder: B): B =
      builder
          .addService(hostServer)
          .addService(ServerInterceptors.intercept(accountServer, SentCredential))
          .addService(ServerInterceptors.intercept(paperAccountServer, SentCredential))
          .addService(health.healthService)

  /** Reports the gateway and each of its services as serving, to whoever checks its health. */
  fun serving() = SERVICES.forEach { health.setStatus(it, ServingStatus.SERVING) }

  /** Reports the gateway as not serving, for good: it is shutting down. */
  fun stopping() = health.enterTerminalState()

  companion object {
    /** What the health service answers for: the server as a whole, and each service by name. */
    val SERVICES: List<String> =
        listOf(
            HealthStatusManager.SERVICE_NAME_ALL_SERVICES,
            HostServiceGrpc.SERVICE_NAME,
            AccountServiceGrpc.SERVICE_NAME,
            PaperAccountServiceGrpc.SERVICE_NAME,
        )
  }
}
