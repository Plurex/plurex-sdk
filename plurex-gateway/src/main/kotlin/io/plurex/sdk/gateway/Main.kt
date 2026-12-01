package io.plurex.sdk.gateway

import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthCheckResponse.ServingStatus
import io.grpc.health.v1.HealthGrpc
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.netty.shaded.io.netty.handler.ssl.util.InsecureTrustManagerFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking

/** What a gateway is run with. Every setting has a default; see [main]. */
data class GatewaySettings(
    val port: Int = 7070,
    val address: String = "127.0.0.1",
    val plugins: Path = Path.of("/plugins"),
    val tlsCertChain: Path? = null,
    val tlsPrivateKey: Path? = null,
) {
  val tls: Boolean
    get() = tlsCertChain != null

  init {
    if (port !in 0..65535) throw GatewayStartException("$PORT is a port, from 0 to 65535")
    if ((tlsCertChain == null) != (tlsPrivateKey == null))
        throw GatewayStartException("$TLS_CERT_CHAIN and $TLS_PRIVATE_KEY are set together")
  }

  companion object {
    const val PORT = "PLUREX_GATEWAY_PORT"
    const val ADDRESS = "PLUREX_GATEWAY_ADDRESS"
    const val PLUGINS = "PLUREX_GATEWAY_PLUGINS"
    const val TLS_CERT_CHAIN = "PLUREX_GATEWAY_TLS_CERT_CHAIN"
    const val TLS_PRIVATE_KEY = "PLUREX_GATEWAY_TLS_PRIVATE_KEY"

    /**
     * The settings as [env] gives them. A variable that is not set, or is empty, is its default.
     */
    fun from(env: (String) -> String? = System::getenv): GatewaySettings {
      fun set(name: String): String? = env(name)?.trim()?.takeIf { it.isNotEmpty() }
      val defaults = GatewaySettings()
      return GatewaySettings(
          port =
              set(PORT)?.let {
                it.toIntOrNull() ?: throw GatewayStartException("$PORT is a port, from 0 to 65535")
              } ?: defaults.port,
          address = set(ADDRESS) ?: defaults.address,
          plugins = set(PLUGINS)?.let(Path::of) ?: defaults.plugins,
          tlsCertChain = set(TLS_CERT_CHAIN)?.let(Path::of),
          tlsPrivateKey = set(TLS_PRIVATE_KEY)?.let(Path::of),
      )
    }
  }
}

/** A gateway that is serving. Closing it stops it, and closes its plugins. */
class RunningGateway
internal constructor(
    private val gateway: Gateway,
    private val server: Server,
    private val plugins: List<Plugin>,
    private val say: (String) -> Unit,
) : AutoCloseable {
  /** The port it listens on, which is the one it was given unless that was 0. */
  val port: Int = server.port

  val hosts: GatewayHosts
    get() = gateway.hosts

  private var closed = false

  /**
   * Stops taking calls, gives those under way [grace] to end, a stream among them, and then ends
   * them; then closes each plugin, and with it each source that is [AutoCloseable].
   */
  @Synchronized
  fun close(grace: Long, unit: TimeUnit) {
    if (closed) return
    closed = true
    say("The gateway is stopping")
    gateway.stopping()
    server.shutdown()
    try {
      if (!server.awaitTermination(grace, unit)) {
        server.shutdownNow()
        server.awaitTermination(5, TimeUnit.SECONDS)
      }
    } catch (e: InterruptedException) {
      server.shutdownNow()
      Thread.currentThread().interrupt()
    }
    plugins.forEach { it.close() }
    say("The gateway has stopped")
  }

  override fun close() = close(10, TimeUnit.SECONDS)
}

/**
 * Starts a gateway: finds its plugins, gathers their hosts, and serves. Throws
 * [GatewayStartException], with nothing left running, when a plugin or a setting is at fault. [say]
 * is given what a gateway reports of itself as it starts and stops.
 */
fun startGateway(
    settings: GatewaySettings,
    say: (String) -> Unit = ::println,
    warn: (String) -> Unit = { System.err.println(it) },
): RunningGateway {
  val plugins = Plugin.find(settings.plugins)
  try {
    val hosts = runBlocking { GatewayHosts.gather(plugins) }
    if (hosts.all.isEmpty())
        throw GatewayStartException(
            "No execution host was found: put a provider plugin in ${settings.plugins}")
    for (plugin in plugins) {
      val offered = hosts.all.filter { it.plugin == plugin.name }.map { it.described.id }
      if (plugin.name != Plugin.OWN || offered.isNotEmpty())
          say("Hosts from ${plugin.name}: ${offered.joinToString().ifEmpty { "none" }}")
    }

    val address = InetAddress.getByName(settings.address)
    val gateway = Gateway(hosts, log = warn)
    val builder =
        gateway.serveOn(NettyServerBuilder.forAddress(InetSocketAddress(address, settings.port)))
    if (settings.tlsCertChain != null && settings.tlsPrivateKey != null)
        builder.useTransportSecurity(
            settings.tlsCertChain.toFile(), settings.tlsPrivateKey.toFile())
    else if (!address.isLoopbackAddress)
        warn(
            "The gateway serves in plaintext on ${settings.address}, which is not this machine " +
                "alone. Every call carries its account's secret: let nothing reach this address " +
                "from outside the machine, or set ${GatewaySettings.TLS_CERT_CHAIN} and " +
                "${GatewaySettings.TLS_PRIVATE_KEY}")
    val server =
        try {
          builder.build().start()
        } catch (e: Exception) {
          throw GatewayStartException(
              "The gateway could not serve on ${settings.address}:${settings.port}: $e", e)
        }
    gateway.serving()
    val running = RunningGateway(gateway, server, plugins, say)
    say(
        "The gateway serves ${hosts.all.size} host(s) on ${settings.address}:${running.port}, " +
            if (settings.tls) "over TLS" else "in plaintext")
    return running
  } catch (e: Throwable) {
    plugins.forEach { it.close() }
    throw e
  }
}

/**
 * Asks the gateway these settings describe whether it is serving, through the standard gRPC health
 * service, from the machine it runs on. It sends no credential, so over TLS it takes whatever
 * certificate the gateway shows.
 */
fun isServing(settings: GatewaySettings, port: Int = settings.port): Boolean {
  val bound = InetAddress.getByName(settings.address)
  val address = if (bound.isAnyLocalAddress) InetAddress.getLoopbackAddress() else bound
  val builder = NettyChannelBuilder.forAddress(InetSocketAddress(address, port))
  if (settings.tls)
      builder.sslContext(
          GrpcSslContexts.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE).build())
  else builder.usePlaintext()
  val channel: ManagedChannel = builder.build()
  return try {
    HealthGrpc.newBlockingStub(channel)
        .withDeadlineAfter(5, TimeUnit.SECONDS)
        .check(HealthCheckRequest.getDefaultInstance())
        .status == ServingStatus.SERVING
  } catch (e: Exception) {
    false
  } finally {
    channel.shutdownNow()
  }
}

/**
 * Runs a gateway: one process that serves the contract `plurex.execution.hosts.v1` over gRPC, with
 * the hosts its provider plugins add. It keeps no state and no store, holds no credential beyond
 * the call that carries it, decides nothing about an order, carries no market data and sends no
 * telemetry.
 *
 * It is set by environment variables alone:
 *
 * | Variable                         | Default     | Is                                            |
 * |----------------------------------|-------------|-----------------------------------------------|
 * | `PLUREX_GATEWAY_PORT`            | `7070`      | the port to listen on                         |
 * | `PLUREX_GATEWAY_ADDRESS`         | `127.0.0.1` | the address to bind                           |
 * | `PLUREX_GATEWAY_PLUGINS`         | `/plugins`  | the directory the provider plugins are in     |
 * | `PLUREX_GATEWAY_TLS_CERT_CHAIN`  | none        | a certificate chain, as a PEM file            |
 * | `PLUREX_GATEWAY_TLS_PRIVATE_KEY` | none        | the chain's private key, as a PKCS#8 PEM file |
 *
 * **The address.** Every call on an account carries the account's secret in its metadata, so a
 * gateway is reached on the machine it runs on, or over TLS, and by no other way. It therefore
 * binds the loopback address unless told otherwise, and serves in plaintext unless both TLS
 * variables are set, when it serves TLS. Bound in plaintext to any other address it says so on
 * standard error and serves: that is how it runs in a container, whose own network is the machine,
 * with the port published to the host's loopback alone.
 *
 * **Plugins.** A provider plugin is a jar in the plugins directory that names its
 * `ExecutionHostSource` in `META-INF/services/io.plurex.sdk.execution.ExecutionHostSource`, or a
 * directory of jars there, one of which does. Each is loaded once, at start, in a class loader of
 * its own under the gateway's, and asked for its hosts. The gateway does not start when a plugin
 * cannot be loaded, names no source or cannot list its hosts, when two hosts have one ID, or when
 * there is no host at all; it says which plugin is at fault and exits with status 1. A plugin takes
 * no configuration: each provider trades on its exchange's production, and the paper provider
 * reaches the Plurex cloud's. So a gateway with the paper plugin does not start while the cloud
 * cannot be asked for its paper hosts; one without it never calls the cloud.
 *
 * **Health.** The standard gRPC health service answers `SERVING` once the hosts are gathered, for
 * the server as a whole and for each service by name. Run with the one argument `health`, this
 * program asks a gateway with the same settings and exits with status 0 if it is serving and 1 if
 * not, which is what a container's health check runs.
 *
 * **Output.** At start it prints the hosts found, by plugin, and the address it serves on, to
 * standard output; what goes wrong goes to standard error. No credential is ever printed. On
 * `SIGTERM` or `SIGINT` it stops taking calls, gives those under way ten seconds, closes its
 * plugins and exits.
 */
fun main(args: Array<String>) {
  val settings =
      try {
        GatewaySettings.from()
      } catch (e: GatewayStartException) {
        System.err.println("The gateway did not start: ${e.message}")
        exitProcess(1)
      }
  if (args.contentEquals(arrayOf("health"))) exitProcess(if (isServing(settings)) 0 else 1)
  if (args.isNotEmpty()) {
    System.err.println("The gateway takes no argument but health, and is set by its environment")
    exitProcess(2)
  }
  val running =
      try {
        startGateway(settings)
      } catch (e: GatewayStartException) {
        System.err.println("The gateway did not start: ${e.message}")
        exitProcess(1)
      }
  Runtime.getRuntime().addShutdownHook(Thread({ running.close() }, "gateway-shutdown"))
  // The server's threads are daemons: the gateway runs until it is told to stop.
  Thread.currentThread().join()
}
