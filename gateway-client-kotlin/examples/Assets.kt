// Find which asset a host's name stands for, and the name another host uses for that asset.
//
// A host gives every asset under its own name. Start a gateway that has the asset catalogue's
// plugin first: the image `-all` holds it. This example needs no API key.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.assets

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.assets.v1.findAssetRequest
import io.plurex.sdk.assets.v1.findNameRequest
import io.plurex.sdk.assets.v1.listAssetsRequest
import io.plurex.sdk.common.v1.InstrumentType
import io.plurex.sdk.gateway.client.GatewayClient

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  // region find-asset
  // Bybit calls Raydium RAYDIUM. The catalogue's identifier for it is RAY.
  val found =
      gateway.assets.findAsset(
          findAssetRequest {
            hostId = "bybit"
            name = "RAYDIUM"
          })
  val asset = found.asset
  println(asset.id)
  // endregion
  check(asset.id == "RAY")

  // region find-name
  // The name another host uses for the same asset, in a perpetual.
  val answer =
      gateway.assets.findName(
          findNameRequest {
            hostId = "bybit-paper"
            assetId = asset.id
            type = InstrumentType.INSTRUMENT_TYPE_PERP
          })
  if (answer.hasName()) println(answer.name)
  // endregion
  check(answer.name == "RAYDIUM")

  // region no-asset
  // 1000PEPE is a unit that a perpetual is quoted in, so the catalogue has no asset for it.
  val unit =
      gateway.assets.findAsset(
          findAssetRequest {
            hostId = "bybit"
            name = "1000PEPE"
          })
  if (!unit.hasAsset()) println("1000PEPE has no asset")
  // endregion
  check(!unit.hasAsset())

  // region list-assets
  var count = 0
  var cursor: String? = null
  do {
    val page = gateway.assets.listAssets(listAssetsRequest { cursor?.let { this.cursor = it } })
    count += page.itemsCount
    cursor = if (page.hasNextCursor()) page.nextCursor else null
  } while (cursor != null)
  println("$count assets")
  // endregion
  check(count > 500)
  channel.shutdownNow()
}
