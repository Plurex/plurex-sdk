package io.plurex.sdk.gateway

import io.grpc.ServerServiceDefinition
import io.grpc.reflection.v1.ServerReflectionGrpc
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.gateway.extension.GatewayCore

/**
 * The hosts and venues of a gateway, in the form an extension receives them. It always gives what
 * [offeredHosts] and [offeredVenues] hold now.
 */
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
 * The services that the extensions of [plugins] add, in the order of the plugins. Each extension is
 * asked once, with [core]. [say] receives a message with the services each plugin adds. The gateway
 * does not start, and the error names the plugin, in any of these cases: an extension throws, a
 * plugin's extensions add no service, or a service has the name of one of the gateway's own
 * services or of another added one.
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
