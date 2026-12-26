package io.plurex.sdk.gateway

import io.grpc.ServerServiceDefinition
import io.grpc.reflection.v1.ServerReflectionGrpc
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.gateway.extension.GatewayCore

/** A gateway's own parts as an extension is given them: what [hosts] and [venues] hold now. */
internal class Core(
    private val offeredHosts: GatewayHosts,
    private val offeredVenues: GatewayVenues
) : GatewayCore {
  override val hosts: List<ExecutionHost>
    get() = offeredHosts.all.map { it.execution }

  override val venues: List<ExecutionVenue>
    get() = offeredVenues.all.map { it.execution }
}

/**
 * The services the extensions of [plugins] add, each asked once with [core], in the order of the
 * plugins. [say] is told which services each plugin adds. An extension that throws, one that adds
 * nothing, and a service with the name of one of the gateway's own or of another that is added,
 * each stop the gateway, with the plugin named.
 */
internal fun addedServices(
    plugins: List<Plugin>,
    core: GatewayCore,
    say: (String) -> Unit,
): List<ServerServiceDefinition> {
  val from =
      (Gateway.SERVICES + ServerReflectionGrpc.SERVICE_NAME).associateWithTo(mutableMapOf()) {
        "the gateway"
      }
  val added = mutableListOf<ServerServiceDefinition>()
  for (plugin in plugins) {
    if (plugin.extensions.isEmpty()) continue
    val services =
        plugin.extensions.flatMap { extension ->
          try {
            extension.services(core)
          } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            throw GatewayStartException(
                "The plugin ${plugin.name} could not add its services: ${e.message ?: e}", e)
          }
        }
    if (services.isEmpty())
        throw GatewayStartException(
            "The plugin ${plugin.name} names an extension that adds no service")
    for (service in services) {
      val name = service.serviceDescriptor.name
      val other = from.put(name, plugin.name)
      if (other != null)
          throw GatewayStartException(
              "Two services have the name $name: one from $other, one from ${plugin.name}")
      added += service
    }
    say("Services from ${plugin.name}: ${services.joinToString { it.serviceDescriptor.name }}")
  }
  return added
}
