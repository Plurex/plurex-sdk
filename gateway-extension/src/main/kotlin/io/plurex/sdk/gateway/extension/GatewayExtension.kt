package io.plurex.sdk.gateway.extension

import io.grpc.ServerServiceDefinition
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.venue.ExecutionVenue

/**
 * What a plugin that extends a gateway's API gives the gateway: gRPC services of its own, which the
 * gateway serves beside the contract. Such a plugin is not a provider. It offers no host and no
 * venue; it adds calls, and can build them on what the providers offer.
 *
 * A gateway finds it by its name in
 * `META-INF/services/io.plurex.sdk.gateway.extension.GatewayExtension` and makes it with no
 * argument. A plugin can name an extension, a source of hosts, a source of venues, or any of them
 * together. An extension that is [AutoCloseable] is closed when the gateway stops.
 */
interface GatewayExtension {
  /**
   * The services this extension adds. The gateway asks once, when it starts, and serves each for as
   * long as it runs. [core] is the gateway's own parts, for a service to be built on: keep it, and
   * read it when a call is served, because what it holds grows.
   *
   * A service has a name no other service of the gateway has: its own package, and not one of
   * `plurex.execution` or `plurex.paper`. Throw an exception where the services cannot be made: the
   * gateway then does not start, and says the exception's message.
   */
  fun services(core: GatewayCore): List<ServerServiceDefinition>
}

/**
 * The parts of a gateway an extension's services are built on. What it holds is what the gateway
 * serves from, read when it is asked for.
 */
interface GatewayCore {
  /**
   * Every host the gateway offers now. A provider that could not list its hosts when the gateway
   * started is asked again, and its hosts are added when it answers, so this only grows: a host
   * that is here does not change and does not leave.
   */
  val hosts: List<ExecutionHost>

  /** Every venue the gateway offers now. It only grows, as [hosts] does. */
  val venues: List<ExecutionVenue>
}
