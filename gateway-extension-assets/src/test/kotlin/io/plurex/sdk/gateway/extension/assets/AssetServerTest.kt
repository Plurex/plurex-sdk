package io.plurex.sdk.gateway.extension.assets

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.plurex.sdk.assets.Asset
import io.plurex.sdk.assets.AssetCatalogue
import io.plurex.sdk.assets.AssetCategory
import io.plurex.sdk.assets.MarketKind
import io.plurex.sdk.assets.v1.AssetCategory as AssetCategoryP
import io.plurex.sdk.assets.v1.AssetServiceGrpc
import io.plurex.sdk.assets.v1.AssetServiceGrpcKt.AssetServiceCoroutineStub
import io.plurex.sdk.assets.v1.findAssetRequest
import io.plurex.sdk.assets.v1.findNameRequest
import io.plurex.sdk.assets.v1.getAssetRequest
import io.plurex.sdk.assets.v1.listAssetsRequest
import io.plurex.sdk.common.v1.InstrumentType
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.contract.errorDetail
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.gateway.extension.GatewayCore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class AssetServerTest {
  private val catalogue =
      AssetCatalogue(
          listOf(
              Asset("BTC", AssetCategory.CRYPTO, names = mapOf("alpha" to listOf("XBT"))),
              // On beta, the name CAT means a different asset, which is not in the catalogue.
              Asset("CAT", AssetCategory.CRYPTO, names = mapOf("alpha" to listOf("CAT"))),
              Asset(
                  "RAY",
                  AssetCategory.CRYPTO,
                  names = mapOf("alpha" to listOf("RAY", "RAYSOL"), "beta" to listOf("RAYDIUM")),
                  byKind =
                      mapOf(
                          "alpha" to
                              mapOf(MarketKind.SPOT to "RAY", MarketKind.PERPETUAL to "RAYSOL"))),
              Asset("USD", AssetCategory.FIAT, names = mapOf("beta" to listOf("USD"))),
              Asset(
                  "USDT",
                  AssetCategory.STABLECOIN,
                  stableFor = "USD",
                  names = mapOf("alpha" to listOf("USDT"), "beta" to listOf("USDT"))),
          ),
          ranking = listOf("USDT", "USD", "BTC"))

  private fun exchange(provider: String, id: String = provider): ExecutionHost =
      FakeExecutionHost(account = Credential.ApiKey(provider, "key", "secret"), id = id)

  private fun paper(id: String, models: String): ExecutionHost =
      FakeExecutionHost(
          account = Credential.PaperApiKey("paper", "plxp_key", "secret"), id = id, models = models)

  /**
   * The hosts that the gateway offers. A test adds to them, as a provider that answers late does.
   * The host of beta is not among them, but the catalogue still has its names.
   */
  private val offered =
      mutableListOf(
          exchange("alpha", id = "alpha-host"),
          paper("alpha-paper", models = "alpha-host"),
          paper("beta-paper", models = "beta"),
          paper("gamma-paper", models = "gamma"))

  private val core =
      object : GatewayCore {
        override val hosts: List<ExecutionHost>
          get() = offered.toList()

        override val venues: List<ExecutionVenue> = emptyList()
      }

  private val name = InProcessServerBuilder.generateName()
  private val server: Server =
      InProcessServerBuilder.forName(name)
          .directExecutor()
          .addService(AssetServer(catalogue, GatewayHosts(core), pageSize = 2))
          .build()
          .start()
  private val channel: ManagedChannel =
      InProcessChannelBuilder.forName(name).directExecutor().build()
  private val assets = AssetServiceCoroutineStub(channel)

  @AfterEach
  fun close() {
    channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
    server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
  }

  private fun assetOf(host: String, name: String): String? = runBlocking {
    val found =
        assets.findAsset(
            findAssetRequest {
              hostId = host
              this.name = name
            })
    if (found.hasAsset()) found.asset.id else null
  }

  private fun nameOf(host: String, asset: String, type: InstrumentType): String? = runBlocking {
    val found =
        assets.findName(
            findNameRequest {
              hostId = host
              assetId = asset
              this.type = type
            })
    if (found.hasName()) found.name else null
  }

  private fun failureOf(call: suspend () -> Any?): StatusException =
      runBlocking { runCatching { call() }.exceptionOrNull() } as StatusException

  @Test
  fun `a host's name is found as the asset its provider uses it for`() {
    assertThat(assetOf("alpha-host", "XBT")).isEqualTo("BTC")
    assertThat(assetOf("alpha-host", "RAYSOL")).isEqualTo("RAY")
    assertThat(assetOf("beta", "RAYDIUM")).isEqualTo("RAY")
  }

  @Test
  fun `a name that is not confirmed on the host has no asset, even an identifier`() {
    assertThat(assetOf("alpha-host", "BTC")).isEqualTo(null)
    assertThat(assetOf("beta", "CAT")).isEqualTo(null)
    assertThat(assetOf("beta", "1000PEPE")).isEqualTo(null)
  }

  @Test
  fun `an asset is given whole, its providers in order with the names of each`() = runBlocking {
    val ray = assets.getAsset(getAssetRequest { assetId = "RAY" }).asset

    assertThat(ray.category).isEqualTo(AssetCategoryP.ASSET_CATEGORY_CRYPTO)
    assertThat(ray.hasStableFor()).isFalse()
    assertThat(ray.providersList.map { it.providerId }).containsExactly("alpha", "beta")
    val alpha = ray.providersList.first()
    assertThat(alpha.namesList).containsExactly("RAY", "RAYSOL")
    assertThat(alpha.byTypeList.map { it.type to it.name })
        .containsExactly(
            InstrumentType.INSTRUMENT_TYPE_SPOT to "RAY",
            InstrumentType.INSTRUMENT_TYPE_PERP to "RAYSOL",
            InstrumentType.INSTRUMENT_TYPE_PERP_INV to "RAYSOL")
    assertThat(ray.providersList.last().byTypeList.size).isEqualTo(0)

    val usdt = assets.getAsset(getAssetRequest { assetId = "USDT" }).asset
    assertThat(usdt.category).isEqualTo(AssetCategoryP.ASSET_CATEGORY_STABLECOIN)
    assertThat(usdt.stableFor).isEqualTo("USD")
  }

  @Test
  fun `the name on a host is its one name, or the one it uses for that type of instrument`() {
    assertThat(nameOf("alpha-host", "BTC", InstrumentType.INSTRUMENT_TYPE_OPTION)).isEqualTo("XBT")
    assertThat(nameOf("alpha-host", "RAY", InstrumentType.INSTRUMENT_TYPE_SPOT)).isEqualTo("RAY")
    assertThat(nameOf("alpha-host", "RAY", InstrumentType.INSTRUMENT_TYPE_PERP)).isEqualTo("RAYSOL")
    assertThat(nameOf("alpha-host", "RAY", InstrumentType.INSTRUMENT_TYPE_PERP_INV))
        .isEqualTo("RAYSOL")
    assertThat(nameOf("beta", "RAY", InstrumentType.INSTRUMENT_TYPE_PERP)).isEqualTo("RAYDIUM")
  }

  @Test
  fun `there is no name where the asset is not on the host, is not seen in the type, or is none`() {
    assertThat(nameOf("beta", "BTC", InstrumentType.INSTRUMENT_TYPE_SPOT)).isEqualTo(null)
    assertThat(nameOf("alpha-host", "RAY", InstrumentType.INSTRUMENT_TYPE_FUTURE_INV))
        .isEqualTo(null)
    assertThat(nameOf("alpha-host", "NONE", InstrumentType.INSTRUMENT_TYPE_SPOT)).isEqualTo(null)
  }

  @Test
  fun `a paper host is asked of by the names of the host it models`() {
    assertThat(assetOf("alpha-paper", "XBT")).isEqualTo("BTC")
    assertThat(nameOf("alpha-paper", "RAY", InstrumentType.INSTRUMENT_TYPE_PERP))
        .isEqualTo("RAYSOL")
  }

  @Test
  fun `a host the gateway does not list is answered for from the catalogue, and so is its paper host`() {
    assertThat(assetOf("beta", "RAYDIUM")).isEqualTo("RAY")
    assertThat(assetOf("beta-paper", "RAYDIUM")).isEqualTo("RAY")
    assertThat(nameOf("beta-paper", "RAY", InstrumentType.INSTRUMENT_TYPE_SPOT))
        .isEqualTo("RAYDIUM")
  }

  @Test
  fun `a paper host that models a host the catalogue has no names for has no asset for any name`() {
    assertThat(assetOf("gamma-paper", "BTC")).isEqualTo(null)
  }

  @Test
  fun `a host neither the gateway nor the catalogue knows is not found, until it is listed`() {
    val failure = failureOf {
      assets.findName(
          findNameRequest {
            hostId = "gamma"
            assetId = "USDT"
            type = InstrumentType.INSTRUMENT_TYPE_SPOT
          })
    }
    assertThat(failure.status.code).isEqualTo(Status.Code.NOT_FOUND)
    assertThat(failure.errorDetail()!!.code).isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(failure.errorDetail()!!.message)
        .isEqualTo("No host gamma is listed, and the catalogue has no names for one")

    offered += exchange("alpha", id = "gamma")

    assertThat(nameOf("gamma", "BTC", InstrumentType.INSTRUMENT_TYPE_SPOT)).isEqualTo("XBT")
    assertThat(assetOf("gamma-paper", "XBT")).isEqualTo("BTC")
  }

  @Test
  fun `an asset the catalogue does not have is not found`() {
    val failure = failureOf { assets.getAsset(getAssetRequest { assetId = "NONE" }) }

    assertThat(failure.status.code).isEqualTo(Status.Code.NOT_FOUND)
    assertThat(failure.errorDetail()!!.message).isEqualTo("The catalogue has no asset NONE")
  }

  @Test
  fun `the assets are listed in pages, in order of identifier`() = runBlocking {
    val pages = mutableListOf<List<String>>()
    var cursor: String? = null
    do {
      val page = assets.listAssets(listAssetsRequest { cursor?.let { this.cursor = it } })
      pages += page.itemsList.map { it.id }
      cursor = page.nextCursor.takeIf { page.hasNextCursor() }
    } while (cursor != null)

    assertThat(pages).containsExactly(listOf("BTC", "CAT"), listOf("RAY", "USD"), listOf("USDT"))
  }

  @Test
  fun `a cursor that was not issued is refused`() {
    val failure = failureOf { assets.listAssets(listAssetsRequest { cursor = "made-up" }) }

    assertThat(failure.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    assertThat(failure.errorDetail()!!.code).isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `a request that breaks the contract's rules is refused, each fault named`() {
    val failure = failureOf {
      assets.findName(
          findNameRequest {
            hostId = "beta"
            assetId = "not an identifier"
          })
    }

    assertThat(failure.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    val detail = failure.errorDetail()!!
    assertThat(detail.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(detail.issues.map { it.path }).containsExactly("asset_id", "type")
  }

  @Test
  fun `the extension adds the one service, over the catalogue the jar holds`() {
    val services = AssetsExtension().services(core)

    assertThat(services.map { it.serviceDescriptor.name })
        .containsExactly(AssetServiceGrpc.SERVICE_NAME)
    assertThat(AssetCatalogue.load().byIdentifier("BTC")).isNotNull()
    assertThat(services.single().methods.size == 4).isTrue()
  }
}
