package io.plurex.sdk.gateway.extension.assets

import io.grpc.ServerServiceDefinition
import io.plurex.sdk.assets.AssetCatalogue
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.gateway.extension.GatewayCore
import io.plurex.sdk.gateway.extension.GatewayExtension

/**
 * The asset catalogue as a plugin of a gateway: it adds `plurex.assets.v1.AssetService`, which
 * answers from the catalogue this jar holds, for the hosts the gateway offers.
 */
class AssetsExtension : GatewayExtension {
  override fun services(core: GatewayCore): List<ServerServiceDefinition> =
      listOf(AssetServer(AssetCatalogue.load(), GatewayHosts(core)).bindService())
}

/**
 * The hosts a gateway offers. A paper host uses the names of the host it models, and a host is of
 * the provider it says. A model host the gateway does not offer is taken to have its provider's ID.
 */
internal class GatewayHosts(private val core: GatewayCore) : ListedHosts {
  override suspend fun providerOf(hostId: String): String? {
    val hosts = core.hosts.map { it.host }
    val host = hosts.find { it.id == hostId } ?: return null
    val exchange = (host.kind as? HostKind.Paper)?.modelHostId ?: hostId
    return hosts.find { it.id == exchange }?.providerId ?: exchange
  }
}
