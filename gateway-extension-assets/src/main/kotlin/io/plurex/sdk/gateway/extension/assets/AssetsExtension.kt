package io.plurex.sdk.gateway.extension.assets

import io.grpc.ServerServiceDefinition
import io.plurex.sdk.assets.AssetCatalogue
import io.plurex.sdk.gateway.extension.GatewayCore
import io.plurex.sdk.gateway.extension.GatewayExtension

/**
 * The asset catalogue as a plugin of a gateway: it adds `plurex.assets.v1.AssetService`, which
 * answers from the catalogue this jar holds, for the hosts the gateway offers.
 */
class AssetsExtension : GatewayExtension {
  override fun services(core: GatewayCore): List<ServerServiceDefinition> =
      listOf(AssetServer(core, AssetCatalogue.load()).bindService())
}
