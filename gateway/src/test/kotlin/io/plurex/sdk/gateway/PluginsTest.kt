package io.plurex.sdk.gateway

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNotSameAs
import assertk.assertions.isNull
import assertk.assertions.isSameAs
import assertk.assertions.isTrue
import io.grpc.CallOptions
import io.grpc.ManagedChannel
import io.grpc.MethodDescriptor
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.reflection.v1.ServerReflectionGrpc
import io.grpc.reflection.v1.ServerReflectionRequest
import io.grpc.reflection.v1.ServerReflectionResponse
import io.grpc.stub.ClientCalls
import io.grpc.stub.StreamObserver
import io.plurex.sdk.assets.v1.findAssetRequest
import io.plurex.sdk.assets.v1.findNameRequest
import io.plurex.sdk.assets.v1.getAssetRequest
import io.plurex.sdk.assets.v1.listAssetsRequest
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.execution.ProviderFactory
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listMarketsRequest
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.VenueCredential
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineStub
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.gateway.client.GatewayClient
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.jar.JarOutputStream
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectory
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Tests a gateway started as a user starts it, with the plugin jars that the providers' builds
 * make. No test here calls an exchange. The requests that a plugin sends to its exchange go to
 * [StandInExchanges].
 */
class PluginsTest {
  companion object {
    private lateinit var exchanges: StandInExchanges

    @JvmStatic
    @BeforeAll
    fun standIn() {
      exchanges = StandInExchanges()
    }

    @JvmStatic @AfterAll fun standDown() = exchanges.close()
  }

  @BeforeEach
  fun reachable() {
    exchanges.away = false
    exchanges.asked.clear()
  }

  @TempDir lateinit var directory: Path

  /** The plugin jars that the build made, by provider. */
  private val built: Map<String, Path> =
      System.getProperty("plurex.test.plugins")
          .split(File.pathSeparator)
          .map(Path::of)
          .associateBy { jar ->
            listOf("binance", "bybit", "valr", "paper").single { it in jar.name }
          }

  private fun mount(provider: String, at: Path = directory.resolve("$provider.jar")): Path =
      built.getValue(provider).copyTo(at)

  private fun failureOf(start: () -> Any?): GatewayStartException =
      runCatching(start).exceptionOrNull() as GatewayStartException

  private fun gather(): Pair<List<Plugin>, GatewayHosts> {
    val plugins = Plugin.find(directory)
    return plugins to GatewaySources(plugins).also { it.gather() }.hosts
  }

  @Test
  fun `the build made a plugin jar for each provider`() {
    assertThat(built.keys).isEqualTo(setOf("binance", "bybit", "valr", "paper"))
    for (jar in built.values) assertThat(jar.name).contains("-plugin.jar")
  }

  @Test
  fun `the paper plugin is the provider alone, and is found without the cloud being called`() {
    val jar = mount("paper")
    val classes =
        java.util.zip.ZipFile(jar.toFile()).use { zip ->
          zip.entries().toList().map { it.name }.filter { it.endsWith(".class") }
        }
    assertThat(classes.all { it.startsWith("io/plurex/sdk/provider/paper/") }, name = "$classes")
        .isEqualTo(true)

    // The plugin takes all its other classes from the gateway. Here it is loaded with the gateway's
    // own classes, as a gateway loads it, and its provider is made. The test does not ask for its
    // hosts, because that would call Plurex Cloud.
    val plugins = Plugin.find(directory)
    try {
      val paper = plugins.single { it.name == "paper.jar" }
      assertThat(paper.providers.map { it::class.java.name })
          .isEqualTo(listOf("io.plurex.sdk.provider.paper.PaperProvider"))
    } finally {
      plugins.forEach { it.close() }
    }
  }

  @Test
  fun `the plugins in the directory add their hosts, as each describes itself`() {
    mount("binance")
    mount("bybit")
    mount("valr")
    directory.resolve("README.txt").writeText("Not a plugin")
    directory.resolve(".hidden.jar").writeText("Not a plugin either")

    val (plugins, hosts) = gather()
    try {
      assertThat(plugins.map { it.name })
          .containsExactly(Plugin.OWN, "binance.jar", "bybit.jar", "valr.jar")
      assertThat(plugins.first().providers).isEmpty()
      assertThat(hosts.all.map { it.described.id to it.plugin })
          .containsExactly("binance" to "binance.jar", "bybit" to "bybit.jar", "valr" to "valr.jar")
      for (host in hosts.all) {
        assertThat(host.described.kind).isEqualTo(HostKind.Exchange)
        assertThat(host.described.supportedCredentialTypes).containsExactly(CredentialType.API_KEY)
        assertThat(host.execution.host).isEqualTo(host.described)
      }
      val bybit = hosts["bybit"]!!.described.capabilities
      val valr = hosts["valr"]!!.described.capabilities
      assertThat(bybit.supportsSubscribeToOrders && valr.supportsSubscribeToOrders).isTrue()
      assertThat(bybit.supportsSubscribeToTransactions).isFalse()
      assertThat(valr.supportsSubscribeToTransactions).isTrue()
      assertThat(bybit.supportsSetMarketPositionMode).isTrue()
      assertThat(valr.supportsSetMarketPositionMode).isFalse()
      assertThat(hosts["bybit-paper"]).isNull()
      // Binance finds an order by its client order ID only within a market, and its capabilities
      // say so.
      val binance = hosts["binance"]!!.described.capabilities
      assertThat(binance.supportsSubscribeToOrders).isTrue()
      assertThat(binance.supportsSubscribeToTransactions).isFalse()
      assertThat(binance.getOrder.supportsByClientOrderId).isFalse()
      assertThat(binance.getOrder.supportsByClientOrderIdForInstrument).isTrue()
    } finally {
      plugins.forEach { it.close() }
    }
  }

  @Test
  fun `a plugin's host is the gateway's ExecutionHost, and its libraries are its own`() {
    mount("bybit")
    mount("valr")

    val (plugins, hosts) = gather()
    try {
      val own = Gateway::class.java.classLoader
      val bybit = hosts["bybit"]!!.execution
      val valr = hosts["valr"]!!.execution
      val loaders = listOf(bybit, valr).map { it.javaClass.classLoader }
      // Each plugin is loaded separately from the gateway and from the other plugin.
      assertThat(loaders[0]).isNotSameAs(own)
      assertThat(loaders[1]).isNotSameAs(own)
      assertThat(loaders[0]).isNotSameAs(loaders[1])
      for ((host, loader) in listOf(bybit, valr).zip(loaders)) {
        // A plugin uses the gateway's own classes for these, even though they could also be in its
        // jar.
        assertThat(host).isInstanceOf(ExecutionHost::class)
        for (shared in
            listOf(
                ExecutionHost::class.java.name,
                ProviderFactory::class.java.name,
                "kotlin.Unit",
                "kotlinx.coroutines.flow.Flow")) {
          assertThat(loader.loadClass(shared), name = shared).isSameAs(own.loadClass(shared))
        }
        // The gateway does not have the classes that only a plugin brings.
        val brought = "io.ktor.client.HttpClient"
        assertThat(loader.loadClass(brought).classLoader).isSameAs(loader)
        assertThat(runCatching { own.loadClass(brought) }.exceptionOrNull())
            .isNotNull()
            .isInstanceOf(ClassNotFoundException::class)
      }
      // One plugin does not share its classes with the other.
      assertThat(loaders[0].loadClass("okhttp3.OkHttpClient"))
          .isNotSameAs(loaders[1].loadClass("okhttp3.OkHttpClient"))
      assertThat(runCatching { own.loadClass(bybit.javaClass.name) }.exceptionOrNull()).isNotNull()
    } finally {
      plugins.forEach { it.close() }
    }
  }

  @Test
  fun `a plugin jar does not hold what the gateway provides`() {
    // The paper plugin has no libraries in its jar. An earlier test checks that.
    for (jar in (built - "paper").values) {
      java.util.jar.JarFile(jar.toFile()).use { file ->
        val entries = file.entries().toList().map { it.name }
        assertThat(entries.filter { it.startsWith("io/plurex/sdk/execution/") }, name = jar.name)
            .isEmpty()
        assertThat(entries.filter { it.startsWith("kotlin/") }, name = jar.name).isEmpty()
        assertThat(entries.filter { it.startsWith("kotlinx/coroutines/flow/") }, name = jar.name)
            .isEmpty()
        assertThat(entries, name = jar.name)
            .contains("META-INF/services/io.plurex.sdk.execution.ProviderFactory")
        // ktor finds its engine through a service file. The build merges that file in from the
        // engine's jar.
        assertThat(entries, name = jar.name)
            .contains("META-INF/services/io.ktor.client.HttpClientEngineContainer")
      }
    }
  }

  @Test
  fun `a plugin is made by its factory, with the settings and the way out it is given`() {
    mount("binance")
    val asked = CopyOnWriteArrayList<URI>()
    val nowhere =
        object : ProxySelector() {
          override fun select(uri: URI): List<Proxy> {
            asked += uri
            return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", closedPort())))
          }

          override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {}
        }
    val settings =
        mapOf(
            "PLUREX_PROVIDER_BINANCE_COMPONENTS" to "spot",
            "PLUREX_PROVIDER_BINANCE_SPOT_REST_URL" to "https://exchange.invalid")

    val plugins = Plugin.find(directory, variables = settings::get, proxies = nowhere)
    try {
      val provider = plugins.single { it.name == "binance.jar" }.providers.single()
      assertThat(provider.target.toString()).contains("spot")
      // The plugin describes its host before it has made any call.
      val host = runBlocking { provider.hosts().single() }
      assertThat(host.host.id).isEqualTo("binance")
      assertThat(asked).isEmpty()

      val failure = runCatching { runBlocking { host.refreshMarkets(Duration.INFINITE) } }
      assertThat((failure.exceptionOrNull() as ExecutionHostException).error.code)
          .isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(asked.map { it.host }.distinct()).containsExactly("exchange.invalid")
    } finally {
      plugins.forEach { it.close() }
    }
  }

  @Test
  fun `a plugin can be a directory of jars`() {
    mount("valr", directory.resolve("valr").createDirectory().resolve("provider.jar"))

    val (plugins, hosts) = gather()
    try {
      assertThat(hosts.all.map { it.described.id to it.plugin }).containsExactly("valr" to "valr")
    } finally {
      plugins.forEach { it.close() }
    }
  }

  @Test
  fun `two hosts with one ID stop the gateway, which names both plugins`() {
    mount("bybit", directory.resolve("first.jar"))
    mount("bybit", directory.resolve("second.jar"))
    mount("valr")

    val failure = failureOf { startGateway(GatewaySettings(port = 0, plugins = directory), {}, {}) }

    assertThat(failure.message!!).contains("first.jar")
    assertThat(failure.message!!).contains("second.jar")
    assertThat(failure.message!!).contains("bybit")
  }

  @Test
  fun `two hosts that take one provider's credentials stop the gateway, which names both`() {
    val spot = ScriptedHost("exchange-spot", provider = "exchange")
    val futures = ScriptedHost("exchange-futures", provider = "exchange")
    val plugins =
        listOf(
            Plugin("spot.jar", listOf(FixedSource(listOf(spot)))),
            Plugin("futures.jar", listOf(FixedSource(listOf(futures)))))

    val failure = failureOf { GatewaySources(plugins).gather() }

    assertThat(failure.message!!).contains("the provider exchange:")
    assertThat(failure.message!!).contains("exchange-spot from spot.jar")
    assertThat(failure.message!!).contains("exchange-futures from futures.jar")
  }

  @Test
  fun `a jar that names no source stops the gateway, which names it`() {
    mount("bybit")
    JarOutputStream(directory.resolve("empty.jar").outputStream()).close()

    val failure = failureOf { startGateway(GatewaySettings(port = 0, plugins = directory), {}, {}) }

    assertThat(failure.message!!).contains("empty.jar")
  }

  @Test
  fun `a file that is no jar, and a directory with none, stop the gateway, named`() {
    directory.resolve("broken.jar").writeText("This is not a jar")
    assertThat(failureOf { Plugin.find(directory) }.message!!).contains("broken.jar")

    Files.delete(directory.resolve("broken.jar"))
    directory.resolve("nothing-here").createDirectory()
    assertThat(failureOf { Plugin.find(directory) }.message!!).contains("nothing-here")
  }

  @Test
  fun `a host described as the contract cannot carry it stops the gateway, named`() {
    val takesNothing = ScriptedHost("takes-nothing", takes = emptyList())

    val failure = failureOf {
      GatewaySources(listOf(Plugin("odd.jar", listOf(FixedSource(listOf(takesNothing)))))).gather()
    }

    assertThat(failure.message!!).contains("odd.jar")
    assertThat(failure.message!!).contains("takes-nothing")
  }

  // A plugin's venues.

  /** The jar of a plugin that offers a venue and no host. */
  private val venuePlugin: Path = Path.of(System.getProperty("plurex.test.venuePlugin"))

  @Test
  fun `a plugin that names venues and no hosts adds its venue, which a gateway serves`() {
    venuePlugin.copyTo(directory.resolve("feed.jar"))
    val said = mutableListOf<String>()

    val running = startGateway(GatewaySettings(port = 0, plugins = directory), said::add, {})
    try {
      val plugged = running.venues.all.single()
      assertThat(plugged.described.id).isEqualTo("plugged")
      assertThat(plugged.plugin).isEqualTo("feed.jar")
      assertThat(plugged.execution).isInstanceOf(ExecutionVenue::class)
      assertThat(plugged.execution.javaClass.classLoader).isNotSameAs(javaClass.classLoader)
      assertThat(running.hosts.all).isEmpty()
      assertThat(said)
          .containsExactly(
              "Venues from feed.jar: plugged",
              "The gateway serves 0 host(s) and 1 venue(s) on 127.0.0.1:${running.port}, " +
                  "without encryption (no TLS)")

      val channel = NettyChannelBuilder.forAddress("127.0.0.1", running.port).usePlaintext().build()
      try {
        val listed = runBlocking {
          VenueServiceCoroutineStub(channel).listVenues(listVenuesRequest {})
        }
        assertThat(listed.itemsList.map { it.id }).containsExactly("plugged")
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
      }
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
  }

  // A plugin that extends the API.

  /** The jar of a plugin that names an extension, and offers no host and no venue. */
  private val extensionPlugin: Path = Path.of(System.getProperty("plurex.test.extensionPlugin"))

  /**
   * The extension plugin's service and its one call, as defined by a client that does not have the
   * plugin's code.
   */
  private object PluggedExtension {
    const val SERVICE = "plugged.extension.v1.PluggedService"

    private object Text : MethodDescriptor.Marshaller<String> {
      override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())

      override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    val OFFERED: MethodDescriptor<String, String> =
        MethodDescriptor.newBuilder(Text, Text)
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Offered"))
            .build()
  }

  /** Makes the extension's one call as a client does, and returns the answer. */
  private fun offered(port: Int): String {
    val channel = NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build()
    return try {
      ClientCalls.blockingUnaryCall(channel, PluggedExtension.OFFERED, CallOptions.DEFAULT, "")
    } finally {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `a plugin that extends the API adds its service, which is built on the gateway's hosts`() {
    mount("bybit")
    extensionPlugin.copyTo(directory.resolve("extra.jar"))
    val said = mutableListOf<String>()
    val settings = GatewaySettings(port = 0, plugins = directory)

    val running = startGateway(settings, said::add, {})
    try {
      assertThat(said).contains("Services from extra.jar: ${PluggedExtension.SERVICE}")
      assertThat(offered(running.port)).isEqualTo("hosts=bybit venues=bybit")
      assertThat(isServing(settings, running.port)).isTrue()
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `a gateway with an extension and no provider starts, and its service sees no host`() {
    extensionPlugin.copyTo(directory.resolve("extra.jar"))

    val running = startGateway(GatewaySettings(port = 0, plugins = directory), {}, {})
    try {
      assertThat(running.hosts.all).isEmpty()
      assertThat(offered(running.port)).isEqualTo("hosts= venues=")
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `two plugins that add a service of one name stop the gateway, which names both`() {
    extensionPlugin.copyTo(directory.resolve("first.jar"))
    extensionPlugin.copyTo(directory.resolve("second.jar"))

    val failure = failureOf { startGateway(GatewaySettings(port = 0, plugins = directory), {}, {}) }

    assertThat(failure.message!!).contains(PluggedExtension.SERVICE)
    assertThat(failure.message!!).contains("first.jar")
    assertThat(failure.message!!).contains("second.jar")
  }

  /** The gateway's reflection service's answer to one request. */
  private fun reflected(
      channel: ManagedChannel,
      ask: ServerReflectionRequest.Builder.() -> Unit,
  ): ServerReflectionResponse {
    val answer = CompletableFuture<ServerReflectionResponse>()
    val questions =
        ServerReflectionGrpc.newStub(channel)
            .serverReflectionInfo(
                object : StreamObserver<ServerReflectionResponse> {
                  override fun onNext(value: ServerReflectionResponse) {
                    answer.complete(value)
                  }

                  override fun onError(error: Throwable) {
                    answer.completeExceptionally(error)
                  }

                  override fun onCompleted() = Unit
                })
    questions.onNext(ServerReflectionRequest.newBuilder().apply(ask).build())
    return answer.get(10, TimeUnit.SECONDS).also { questions.onCompleted() }
  }

  // The asset catalogue's plugin.

  /** The jar of the asset catalogue's plugin, as a user mounts it. */
  private val assetsPlugin: Path = Path.of(System.getProperty("plurex.test.assetsPlugin"))

  @Test
  fun `the asset catalogue's plugin holds the catalogue, and nothing the gateway provides`() {
    java.util.jar.JarFile(assetsPlugin.toFile()).use { file ->
      val entries = file.entries().toList().map { it.name }
      assertThat(assetsPlugin.name).contains("-plugin.jar")
      assertThat(entries).contains("io/plurex/sdk/assets/catalogue.json")
      assertThat(entries)
          .contains("META-INF/services/io.plurex.sdk.gateway.extension.GatewayExtension")
      // The gateway provides the classes generated from the service's contract, so the plugin's jar
      // must not have them.
      assertThat(entries.filter { it.startsWith("io/plurex/sdk/assets/v1/") }).isEmpty()
      assertThat(entries.filter { it.startsWith("io/plurex/sdk/execution/") }).isEmpty()
      assertThat(entries.filter { it.startsWith("io/grpc/") }).isEmpty()
      assertThat(entries.filter { it.startsWith("com/google/") }).isEmpty()
      assertThat(entries.filter { it.startsWith("kotlin/") }).isEmpty()
      assertThat(entries.filter { it.startsWith("kotlinx/coroutines/") }).isEmpty()
    }
  }

  @Test
  fun `a gateway with the asset catalogue's plugin answers for its hosts, by their own names`() {
    mount("binance")
    mount("bybit")
    assetsPlugin.copyTo(directory.resolve("assets.jar"))
    val said = mutableListOf<String>()
    val settings = GatewaySettings(port = 0, plugins = directory)

    val running = startGateway(settings, said::add, {})
    val channel = NettyChannelBuilder.forAddress("127.0.0.1", running.port).usePlaintext().build()
    try {
      assertThat(said).contains("Services from assets.jar: plurex.assets.v1.AssetService")
      assertThat(isServing(settings, running.port)).isTrue()
      // A tool that has none of the contract's files can get them from the gateway, including those
      // of a plugin.
      val described = reflected(channel) { fileContainingSymbol = "plurex.assets.v1.AssetService" }
      assertThat(described.fileDescriptorResponse.fileDescriptorProtoCount > 0).isTrue()
      assertThat(
              reflected(channel) { listServices = "" }
                  .listServicesResponse
                  .serviceList
                  .map { it.name })
          .contains("plurex.execution.hosts.v1.AccountService")
      val assets = GatewayClient(channel).assets
      runBlocking {
        // One asset has different names on two hosts, and two names on one host.
        val onBybit =
            assets.findAsset(
                findAssetRequest {
                  hostId = "bybit"
                  name = "RAYDIUM"
                })
        val onBinance =
            assets.findAsset(
                findAssetRequest {
                  hostId = "binance"
                  name = "RAYSOL"
                })
        assertThat(onBybit.asset.id).isEqualTo("RAY")
        assertThat(onBinance.asset).isEqualTo(onBybit.asset)
        val perpetual =
            assets.findName(
                findNameRequest {
                  hostId = "binance"
                  assetId = "RAY"
                  type = io.plurex.sdk.common.v1.InstrumentType.INSTRUMENT_TYPE_PERP
                })
        assertThat(perpetual.name).isEqualTo("RAYSOL")

        // The catalogue is in the plugin, so it also answers for an exchange that has no plugin
        // here.
        val onValr =
            assets.findAsset(
                findAssetRequest {
                  hostId = "valr"
                  name = "GNT"
                })
        assertThat(onValr.asset.id).isEqualTo("GLM")
        val failure =
            runCatching {
                  assets.findAsset(
                      findAssetRequest {
                        hostId = "nowhere"
                        name = "BTC"
                      })
                }
                .exceptionOrNull() as io.grpc.StatusException
        assertThat(failure.status.code).isEqualTo(io.grpc.Status.Code.NOT_FOUND)

        val first = assets.listAssets(listAssetsRequest {})
        assertThat(first.itemsList.size).isEqualTo(500)
        assertThat(first.hasNextCursor()).isTrue()
        assertThat(assets.getAsset(getAssetRequest { assetId = "USDT" }).asset.stableFor)
            .isEqualTo("USD")
      }
    } finally {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
      running.close(1, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `a plugin of hosts and a plugin of venues add both`() {
    mount("bybit")
    venuePlugin.copyTo(directory.resolve("feed.jar"))

    val plugins = Plugin.find(directory)
    try {
      val sources = GatewaySources(plugins).also { it.gather() }
      val hosts = sources.hosts
      val venues = sources.venues
      assertThat(hosts.all.map { it.plugin to it.described.id })
          .containsExactly("bybit.jar" to "bybit")
      assertThat(venues.all.map { it.plugin to it.described.id })
          .containsExactly("bybit.jar" to "bybit", "feed.jar" to "plugged")
    } finally {
      plugins.forEach { it.close() }
    }
  }

  @Test
  fun `two venues with one ID stop the gateway, which names both plugins`() {
    venuePlugin.copyTo(directory.resolve("first.jar"))
    venuePlugin.copyTo(directory.resolve("second.jar"))

    val failure = failureOf { startGateway(GatewaySettings(port = 0, plugins = directory), {}, {}) }

    assertThat(failure.message!!).contains("first.jar")
    assertThat(failure.message!!).contains("second.jar")
    assertThat(failure.message!!).contains("plugged")
  }

  @Test
  fun `a venue described as the contract cannot carry it stops the gateway, named`() {
    val takesNoKind = StubVenue("odd", VenueCredential("odd", emptyList(), required = true))

    val failure = failureOf {
      GatewaySources(listOf(Plugin("odd.jar", listOf(FixedVenueSource(listOf(takesNoKind))))))
          .gather()
    }

    assertThat(failure.message!!).contains("odd.jar")
    assertThat(failure.message!!).contains("credential.supported_credential_types")
  }

  @Test
  fun `a gateway with no host and no venue does not start`() {
    val missing = directory.resolve("not-there")
    assertThat(Plugin.find(missing).map { it.name }).containsExactly(Plugin.OWN)

    val failure = failureOf { startGateway(GatewaySettings(port = 0, plugins = missing), {}, {}) }

    assertThat(failure.message!!).contains(missing.toString())
  }

  // The gateway as a user runs it.

  private fun hostsOf(channel: ManagedChannel): List<String> =
      try {
        runBlocking {
          GatewayClient(channel).hosts.listHosts(listHostsRequest {}).itemsList.map { it.id }
        }
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
      }

  @Test
  fun `a gateway serves its plugins' hosts on the loopback address, in plaintext, until closed`() {
    mount("bybit")
    mount("valr")
    val said = mutableListOf<String>()
    val warned = mutableListOf<String>()
    val settings = GatewaySettings(port = 0, plugins = directory)

    val running = startGateway(settings, said::add, warned::add)
    try {
      assertThat(running.hosts.all.map { it.described.id }).containsExactly("bybit", "valr")
      assertThat(
              hostsOf(
                  NettyChannelBuilder.forAddress("127.0.0.1", running.port).usePlaintext().build()))
          .containsExactly("bybit", "valr")
      assertThat(isServing(settings, running.port)).isTrue()
      assertThat(said)
          .containsExactly(
              "Provider bybit from bybit.jar: environment prod",
              "Hosts from bybit.jar: bybit",
              "Venues from bybit.jar: bybit",
              "Provider valr from valr.jar: environment prod",
              "Hosts from valr.jar: valr",
              "Venues from valr.jar: valr",
              "The gateway serves 2 host(s) and 2 venue(s) on 127.0.0.1:${running.port}, " +
                  "without encryption (no TLS)")
      assertThat(warned).isEmpty()
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
    assertThat(isServing(settings, running.port)).isFalse()
    assertThat(said.takeLast(2))
        .containsExactly("The gateway is stopping", "The gateway has stopped")
  }

  @Test
  fun `a gateway that serves has its exchanges' markets, and no call for one asks the exchange`() {
    mount("bybit")
    mount("valr")
    val running = startGateway(GatewaySettings(port = 0, plugins = directory), {}, {})
    val channel = NettyChannelBuilder.forAddress("127.0.0.1", running.port).usePlaintext().build()
    try {
      // The exchanges become unreachable before the first call to the gateway.
      exchanges.away = true
      exchanges.asked.clear()
      val gateway = GatewayClient(channel)
      val listed = runBlocking {
        listOf("bybit", "valr").associateWith { id ->
          gateway.hosts.listMarkets(listMarketsRequest { hostId = id }).itemsList.map { it.symbol }
        }
      }
      assertThat(listed).isEqualTo(mapOf("bybit" to listOf("BTCUSDT"), "valr" to listOf("BTCZAR")))
      assertThat(exchanges.asked).isEmpty()
    } finally {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
      running.close(1, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `an exchange that is away when the gateway starts has its host listed once it answers`() {
    mount("bybit")
    exchanges.away = true
    val said = CopyOnWriteArrayList<String>()
    val warned = CopyOnWriteArrayList<String>()

    val running =
        startGateway(GatewaySettings(port = 0, plugins = directory), said::add, warned::add)
    try {
      assertThat(running.hosts.all).isEmpty()
      runBlocking {
        withTimeout(10.seconds) { while (warned.size < 2) delay(10.milliseconds) }
        for (what in listOf("hosts", "venues")) assertThat(
                warned.single {
                  it.startsWith("The provider plugin bybit.jar cannot list its $what yet")
                })
            .contains("UNAVAILABLE: Bybit could not be reached")

        exchanges.away = false
        withTimeout(20.seconds) {
          while (running.hosts.all.isEmpty() || running.venues.all.isEmpty()) delay(10.milliseconds)
        }
      }
      assertThat(running.hosts.all.map { it.described.id }).containsExactly("bybit")
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `a gateway says where each provider is pointed, and its components where it is split`() {
    mount("binance")
    val said = mutableListOf<String>()

    startGateway(GatewaySettings(port = 0, plugins = directory), said::add) {}
        .close(1, TimeUnit.SECONDS)

    // This is printed once, though the provider is both a source of hosts and a source of venues.
    assertThat(said.take(3))
        .containsExactly(
            "Provider binance from binance.jar: environment prod, components spot, usdm, coinm",
            "Hosts from binance.jar: binance",
            "Venues from binance.jar: binance")
  }

  @Test
  fun `bound in plaintext to more than this machine, a gateway says so`() {
    mount("valr")
    val warned = mutableListOf<String>()
    val settings = GatewaySettings(port = 0, address = "0.0.0.0", plugins = directory)

    val running = startGateway(settings, {}, warned::add)
    try {
      assertThat(warned.size).isEqualTo(1)
      assertThat(isServing(settings, running.port)).isTrue()
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `given a certificate chain and its key, a gateway serves TLS and no plaintext`() {
    mount("valr")
    val (chain, key) = selfSigned("gateway.test")
    val warned = mutableListOf<String>()
    val settings =
        GatewaySettings(
            port = 0,
            address = "0.0.0.0",
            plugins = directory,
            tlsCertChain = chain,
            tlsPrivateKey = key)

    val running = startGateway(settings, {}, warned::add)
    try {
      val trusting =
          NettyChannelBuilder.forAddress("127.0.0.1", running.port)
              .sslContext(GrpcSslContexts.forClient().trustManager(chain.toFile()).build())
              .overrideAuthority("gateway.test")
              .build()
      assertThat(hostsOf(trusting)).containsExactly("valr")
      val plaintext =
          NettyChannelBuilder.forAddress("127.0.0.1", running.port).usePlaintext().build()
      assertThat(runCatching { hostsOf(plaintext) }.exceptionOrNull()).isNotNull()
      // The health check runs on the same machine, so it does not matter which name the certificate
      // is for.
      assertThat(isServing(settings, running.port)).isTrue()
      assertThat(warned).isEmpty()
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `a TLS file that cannot be used, and an address that cannot be found, say so`() {
    mount("valr")
    val (chain, key) = selfSigned("gateway.test")
    val nowhere = directory.resolve("../nowhere.pem").normalize()
    val settings = GatewaySettings(port = 0, plugins = directory)

    fun why(settings: GatewaySettings) = failureOf { startGateway(settings, {}, {}) }.message!!

    assertThat(why(settings.copy(tlsCertChain = nowhere, tlsPrivateKey = key)))
        .isEqualTo("PLUREX_GATEWAY_TLS_CERT_CHAIN names a file that cannot be read: $nowhere")
    assertThat(why(settings.copy(tlsCertChain = chain, tlsPrivateKey = nowhere)))
        .isEqualTo("PLUREX_GATEWAY_TLS_PRIVATE_KEY names a file that cannot be read: $nowhere")
    assertThat(why(settings.copy(tlsCertChain = key, tlsPrivateKey = chain)))
        .contains("must be a certificate chain and its private key, each as a PEM file")
    val (_, another) = selfSigned("gateway.test")
    assertThat(why(settings.copy(tlsCertChain = chain, tlsPrivateKey = another)))
        .isEqualTo(
            "The key that PLUREX_GATEWAY_TLS_PRIVATE_KEY names is not the key of the certificate " +
                "that PLUREX_GATEWAY_TLS_CERT_CHAIN names: $another, $chain")
    val lost = settings.copy(address = "gateway.invalid")
    assertThat(why(lost))
        .isEqualTo("PLUREX_GATEWAY_ADDRESS names an address that cannot be found: gateway.invalid")
    assertThat(isServing(lost)).isFalse()
  }

  /** Makes a certificate for [name] and its key, as PEM files, with the JDK's keytool. */
  private fun selfSigned(name: String): Pair<Path, Path> {
    val store = directory.resolve("../store-${System.nanoTime()}.p12").normalize()
    val password = "changeit"
    makeKeyStore(store, listOf(name), password)
    val keys = KeyStore.getInstance("PKCS12")
    Files.newInputStream(store).use { keys.load(it, password.toCharArray()) }
    Files.delete(store)
    fun pem(what: String, der: ByteArray): String {
      val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
      return "-----BEGIN $what-----\n$body\n-----END $what-----\n"
    }
    val chain = store.resolveSibling("chain-${System.nanoTime()}.pem")
    val key = store.resolveSibling("key-${System.nanoTime()}.pem")
    chain.writeText(pem("CERTIFICATE", keys.getCertificate("gateway").encoded))
    key.writeText(pem("PRIVATE KEY", keys.getKey("gateway", password.toCharArray()).encoded))
    return chain to key
  }

  // The settings.

  @Test
  fun `nothing set is the loopback address, port 7070, plaintext and the plugins in slash plugins`() {
    assertThat(GatewaySettings.from { null })
        .isEqualTo(
            GatewaySettings(
                port = 7070,
                address = "127.0.0.1",
                plugins = Path.of("/plugins"),
                tlsCertChain = null,
                tlsPrivateKey = null))
    assertThat(GatewaySettings.from { "" }).isEqualTo(GatewaySettings())
    assertThat(GatewaySettings().tls).isFalse()
  }

  @Test
  fun `each setting is read from its variable`() {
    val env =
        mapOf(
            "PLUREX_GATEWAY_PORT" to "7443",
            "PLUREX_GATEWAY_ADDRESS" to "0.0.0.0",
            "PLUREX_GATEWAY_PLUGINS" to "/opt/plugins",
            "PLUREX_GATEWAY_TLS_CERT_CHAIN" to "/tls/chain.pem",
            "PLUREX_GATEWAY_TLS_PRIVATE_KEY" to "/tls/key.pem",
        )

    val settings = GatewaySettings.from(env::get)

    assertThat(settings)
        .isEqualTo(
            GatewaySettings(
                7443,
                "0.0.0.0",
                Path.of("/opt/plugins"),
                Path.of("/tls/chain.pem"),
                Path.of("/tls/key.pem")))
    assertThat(settings.tls).isTrue()
  }

  @Test
  fun `a port that is none, and half of TLS, are refused`() {
    for (port in listOf("seventy", "70000", "-1")) {
      assertThat(
              failureOf { GatewaySettings.from { name -> port.takeIf { name.endsWith("PORT") } } })
          .isInstanceOf(GatewayStartException::class)
    }
    for (half in listOf("PLUREX_GATEWAY_TLS_CERT_CHAIN", "PLUREX_GATEWAY_TLS_PRIVATE_KEY")) {
      assertThat(
              failureOf { GatewaySettings.from { name -> "/tls/it.pem".takeIf { name == half } } })
          .isInstanceOf(GatewayStartException::class)
    }
  }

  private fun closedPort(): Int = ServerSocket(0).use { it.localPort }
}
