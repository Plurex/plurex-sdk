package io.plurex.sdk.gateway.extension.assets

import io.grpc.ServerServiceDefinition
import io.plurex.sdk.assets.AssetCatalogue
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.gateway.extension.GatewayCore
import io.plurex.sdk.gateway.extension.GatewayExtension

/**
 * The plugin that adds the asset catalogue to a gateway. It adds `plurex.assets.v1.AssetService`,
 * which answers for the hosts the gateway offers, from the catalogue in this jar.
 */
class AssetsExtension : GatewayExtension {
  override fun services(core: GatewayCore): List<ServerServiceDefinition> =
      listOf(AssetServer(AssetCatalogue.load(), GatewayHosts(core)).bindService())
}

/**
 * Finds the provider of a host that the gateway offers. For a paper host, it is the provider of the
 * host it models, whose names it uses. If the gateway does not offer that model host, the model
 * host's ID is taken to be the provider's ID.
 */
internal class GatewayHosts(private val core: GatewayCore) : ListedHosts {
  override suspend fun providerOf(hostId: String): String? {
    val hosts = core.hosts.map { it.host }
    val host = hosts.find { it.id == hostId } ?: return null
    val exchange = (host.kind as? HostKind.Paper)?.modelHostId ?: hostId
    return hosts.find { it.id == exchange }?.providerId ?: exchange
  }
}
