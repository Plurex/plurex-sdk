package io.plurex.sdk.gateway.extension

import io.grpc.ServerServiceDefinition
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.venue.ExecutionVenue

/**
 * A plugin that extends a gateway's API implements this. It gives the gateway extra gRPC services,
 * which the gateway serves beside the contract. Such a plugin is not a provider and offers no host
 * and no venue. It adds calls, which can use the hosts and venues that the providers offer.
 *
 * The plugin names its extension in
 * `META-INF/services/io.plurex.sdk.gateway.extension.GatewayExtension`, which is how the gateway
 * finds it. The class needs a constructor with no arguments. One plugin can contain both an
 * extension and a provider. An extension that is [AutoCloseable] is closed when the gateway stops.
 */
interface GatewayExtension {
  /**
   * The services this extension adds. The gateway asks once, when it starts, and serves them for as
   * long as it runs. [core] gives access to the gateway's hosts and venues. Keep it, and read it
   * each time a call is served, because hosts and venues can be added later.
   *
   * No other service of the gateway can have the same name as one of these. Use your own package,
   * and not one under `plurex.execution` or `plurex.paper`. Throw an exception when the services
   * cannot be made. The gateway then does not start, and prints the exception's message.
   */
  fun services(core: GatewayCore): List<ServerServiceDefinition>
}

/**
 * The parts of a gateway that an extension's services can use. Its properties always give the hosts
 * and venues that the gateway is serving at that moment.
 */
interface GatewayCore {
  /**
   * Every host the gateway offers now. If a provider could not list its hosts when the gateway
   * started, the gateway asks it again and adds its hosts when it answers. Hosts are only ever
   * added: a host that is listed does not change and is never removed.
   */
  val hosts: List<ExecutionHost>

  /** Every venue the gateway offers now. Venues are only ever added, as [hosts] are. */
  val venues: List<ExecutionVenue>
}
