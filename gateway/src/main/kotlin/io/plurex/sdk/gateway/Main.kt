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
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.logging.Filter
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay

/** The settings a gateway runs with. Every setting has a default; see [main]. */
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
    if (port !in 0..65535)
        throw GatewayStartException("$PORT must be a port number from 0 to 65535")
    if ((tlsCertChain == null) != (tlsPrivateKey == null))
        throw GatewayStartException("Set both $TLS_CERT_CHAIN and $TLS_PRIVATE_KEY, or neither")
  }

  companion object {
    const val PORT = "PLUREX_GATEWAY_PORT"
    const val ADDRESS = "PLUREX_GATEWAY_ADDRESS"
    const val PLUGINS = "PLUREX_GATEWAY_PLUGINS"
    const val TLS_CERT_CHAIN = "PLUREX_GATEWAY_TLS_CERT_CHAIN"
    const val TLS_PRIVATE_KEY = "PLUREX_GATEWAY_TLS_PRIVATE_KEY"

    /** Reads the settings from [env]. A variable that is not set, or is empty, gets its default. */
    fun from(env: (String) -> String? = System::getenv): GatewaySettings {
      fun set(name: String): String? = env(name)?.trim()?.takeIf { it.isNotEmpty() }
      val defaults = GatewaySettings()
      return GatewaySettings(
          port =
              set(PORT)?.let {
                it.toIntOrNull()
                    ?: throw GatewayStartException("$PORT must be a port number from 0 to 65535")
              } ?: defaults.port,
          address = set(ADDRESS) ?: defaults.address,
          plugins = set(PLUGINS)?.let(Path::of) ?: defaults.plugins,
          tlsCertChain = set(TLS_CERT_CHAIN)?.let(Path::of),
          tlsPrivateKey = set(TLS_PRIVATE_KEY)?.let(Path::of),
      )
    }
  }
}

/**
 * A gateway that is running. Closing it stops the server, stops asking plugins for their hosts and
 * venues, and closes the plugins.
 */
class RunningGateway
internal constructor(
    private val gateway: Gateway,
    private val server: Server,
    private val plugins: List<Plugin>,
    private val sources: GatewaySources,
    private val say: (String) -> Unit,
) : AutoCloseable {
  /**
   * The port it listens on. It is the port from the settings, unless that was 0, which lets the
   * system choose one.
   */
  val port: Int = server.port

  val hosts: GatewayHosts
    get() = gateway.hosts

  val venues: GatewayVenues
    get() = gateway.venues

  private var closed = false

  /**
   * Stops the gateway. It takes no new calls, and gives the calls and streams under way [grace] to
   * finish before it ends them. Then it stops asking the plugins that have not answered, and closes
   * each plugin and its providers.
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
    sources.close()
    plugins.forEach { it.close() }
    say("The gateway has stopped")
  }

  override fun close() = close(10, TimeUnit.SECONDS)
}

/**
 * Starts a gateway. It finds the plugins, asks each for its hosts and venues and for the services
 * it adds, and starts serving. It waits a short time for the plugins' first answers. If a plugin
 * has failed or has not answered by then, the gateway serves what it has and keeps asking. It adds
 * that plugin's hosts and venues when it answers, as [GatewaySources] describes.
 *
 * Throws [GatewayStartException], with nothing left running, when a plugin or a setting is at
 * fault, or when there is no plugin to ask. [say] receives the messages about starting and
 * stopping, and [warn] receives the problems.
 */
fun startGateway(
    settings: GatewaySettings,
    say: (String) -> Unit = ::println,
    warn: (String) -> Unit = { System.err.println(it) },
): RunningGateway = startGateway(settings, Plugin.find(settings.plugins), say, warn)

/**
 * Starts a gateway with [plugins]. It closes them when the gateway is closed or does not start. The
 * other parameters are passed to [GatewaySources]. [context] is the coroutine context in which the
 * plugins are asked. [wait] waits between two attempts. [tryLimit] is how long one attempt has.
 * [startLimit] is how long to wait for the first answers. [jitter] shortens a wait at random.
 */
internal fun startGateway(
    settings: GatewaySettings,
    plugins: List<Plugin>,
    say: (String) -> Unit,
    warn: (String) -> Unit,
    context: CoroutineContext = Dispatchers.Default,
    wait: suspend (Duration) -> Unit = { delay(it) },
    tryLimit: Duration = GatewaySources.TRY_LIMIT,
    startLimit: Duration = GatewaySources.START_LIMIT,
    jitter: () -> Double = { Random.nextDouble() },
): RunningGateway {
  val sources = GatewaySources(plugins, say, warn, context, wait, tryLimit, startLimit, jitter)
  try {
    sources.gather()
    val hosts = sources.hosts
    val venues = sources.venues
    if (hosts.all.isEmpty() &&
        venues.all.isEmpty() &&
        !sources.waiting &&
        plugins.all { it.extensions.isEmpty() })
        throw GatewayStartException(
            "No execution host, execution venue or extension of the API was found. Put a " +
                "plugin in ${settings.plugins}")
    for (plugin in plugins) {
      // Print each provider's environment first, so that nobody mistakes a demo or a test account
      // for a real one.
      plugin.providers
          .mapNotNull { it.target }
          .forEach { say("Provider ${it.providerId} from ${plugin.name}: $it") }
      val offered = hosts.all.filter { it.plugin == plugin.name }.map { it.described.id }
      val read = venues.all.filter { it.plugin == plugin.name }.map { it.described.id }
      if (offered.isNotEmpty()) say("Hosts from ${plugin.name}: ${offered.joinToString()}")
      if (read.isNotEmpty()) say("Venues from ${plugin.name}: ${read.joinToString()}")
      // A plugin that has not answered yet is reported later, when it answers or when it is found
      // not ready.
      if (offered.isEmpty() &&
          read.isEmpty() &&
          plugin.providers.isNotEmpty() &&
          plugin.name != Plugin.OWN &&
          !sources.waitingForHosts(plugin.name) &&
          !sources.waitingForVenues(plugin.name))
          say("Hosts and venues from ${plugin.name}: none")
    }

    val added = addedServices(plugins, Core(hosts, venues), say)

    val address =
        try {
          InetAddress.getByName(settings.address)
        } catch (e: UnknownHostException) {
          throw GatewayStartException(
              "${GatewaySettings.ADDRESS} names an address that cannot be found: ${settings.address}",
              e)
        }
    val gateway = Gateway(hosts, venues, log = warn, added = added)
    val builder =
        gateway.serveOn(
            NettyServerBuilder.forAddress(InetSocketAddress(address, settings.port))
                // A client sends pings to notice a dead connection, which looks the same as a quiet
                // stream. By default gRPC closes the connection of a client that pings more often
                // than every five minutes. A limit of five seconds leaves room for clients that
                // ping every ten seconds, the shortest interval most clients allow.
                .permitKeepAliveTime(5, TimeUnit.SECONDS))
    if (settings.tlsCertChain != null && settings.tlsPrivateKey != null) {
      val chain = readable(GatewaySettings.TLS_CERT_CHAIN, settings.tlsCertChain)
      val key = readable(GatewaySettings.TLS_PRIVATE_KEY, settings.tlsPrivateKey)
      val belongs =
          try {
            builder.useTransportSecurity(chain, key)
            keyBelongsTo(chain, key)
          } catch (e: IllegalArgumentException) {
            throw GatewayStartException(
                "${GatewaySettings.TLS_CERT_CHAIN} and ${GatewaySettings.TLS_PRIVATE_KEY} must be " +
                    "a certificate chain and its private key, each as a PEM file: " +
                    listOfNotNull(e.message, e.cause?.message).joinToString(": "),
                e)
          }
      if (!belongs)
          throw GatewayStartException(
              "The key that ${GatewaySettings.TLS_PRIVATE_KEY} names is not the key of the " +
                  "certificate that ${GatewaySettings.TLS_CERT_CHAIN} names: $key, $chain")
    } else if (!address.isLoopbackAddress)
        warn(
            "The gateway serves without encryption (no TLS) on ${settings.address}, which is " +
                "not limited to this machine. Every call carries its account's secret: block this address " +
                "from other machines, or set ${GatewaySettings.TLS_CERT_CHAIN} and " +
                "${GatewaySettings.TLS_PRIVATE_KEY}")
    val server =
        try {
          builder.build().start()
        } catch (e: Exception) {
          throw GatewayStartException(
              "The gateway could not serve on ${settings.address}:${settings.port}: $e", e)
        }
    gateway.serving()
    val running = RunningGateway(gateway, server, plugins, sources, say)
    say(
        "The gateway serves ${hosts.all.size} host(s) and ${venues.all.size} venue(s) on " +
            "${settings.address}:${running.port}, " +
            if (settings.tls) "over TLS" else "without encryption (no TLS)")
    sources.keepAsking()
    return running
  } catch (e: Throwable) {
    sources.close()
    plugins.forEach { it.close() }
    throw e
  }
}

/**
 * The file at [path], which the setting [name] gives. Throws when the file is missing or cannot be
 * read.
 */
private fun readable(name: String, path: Path): File {
  if (!Files.isRegularFile(path) || !Files.isReadable(path))
      throw GatewayStartException("$name names a file that cannot be read: $path")
  return path.toFile()
}

/**
 * Asks the gateway with these settings whether it is serving, through the standard gRPC health
 * service, from the machine it runs on. It sends no credential, so over TLS it accepts any
 * certificate the gateway shows.
 */
fun isServing(settings: GatewaySettings, port: Int = settings.port): Boolean {
  val bound =
      try {
        InetAddress.getByName(settings.address)
      } catch (e: UnknownHostException) {
        return false
      }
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
 * Hides one warning of the gRPC library. A gRPC channel logs it, with a stack trace, each time the
 * name of the server it calls cannot be resolved. A provider plugin that calls over gRPC, as the
 * paper plugin does, fails its call for the same reason, and the gateway already reports that once,
 * in one line. Nothing else that the library logs is hidden.
 */
internal object QuietNameResolution {
  /**
   * The logger of a gRPC channel. It is held here because Java can otherwise discard the logger,
   * and the filter with it.
   */
  val logger: Logger = Logger.getLogger("io.grpc.internal.ManagedChannelImpl")

  private const val UNRESOLVED = "[{0}] Failed to resolve name."

  /** Adds the filter to the logger. A second call changes nothing. */
  @Synchronized
  fun set() {
    val before = logger.filter
    if (before is Quiet) return
    logger.filter = Quiet(before)
  }

  private class Quiet(private val before: Filter?) : Filter {
    override fun isLoggable(record: LogRecord): Boolean =
        record.message?.startsWith(UNRESOLVED) != true && (before?.isLoggable(record) ?: true)
  }
}

/**
 * Runs a gateway: one process that serves the contracts `plurex.execution.hosts.v1` and
 * `plurex.execution.venues.v1` over gRPC, with the hosts and venues that its provider plugins add.
 * It keeps no state and no store. It holds a credential only for the call that carries it, and
 * market data only for the stream that carries it. It decides nothing about an order, and sends no
 * telemetry.
 *
 * It is configured by environment variables alone:
 *
 * | Variable                         | Default     | Meaning                                       |
 * |----------------------------------|-------------|-----------------------------------------------|
 * | `PLUREX_GATEWAY_PORT`            | `7070`      | the port to listen on                         |
 * | `PLUREX_GATEWAY_ADDRESS`         | `127.0.0.1` | the address to bind to                        |
 * | `PLUREX_GATEWAY_PLUGINS`         | `/plugins`  | the directory the provider plugins are in     |
 * | `PLUREX_GATEWAY_TLS_CERT_CHAIN`  | none        | a certificate chain, as a PEM file            |
 * | `PLUREX_GATEWAY_TLS_PRIVATE_KEY` | none        | the chain's private key, as a PKCS#8 PEM file |
 *
 * **The address.** Every call on an account carries the account's secret in its metadata, so a
 * gateway should be reached only from the machine it runs on, or over TLS. By default, therefore,
 * it binds the loopback address, and it serves in plaintext unless both TLS variables are set, in
 * which case it serves TLS. If it is bound in plaintext to any other address, it says so on
 * standard error and serves anyway. That is how it runs in a container: the container's own network
 * counts as the machine, and the port is published only to the loopback address of the machine the
 * container runs on.
 *
 * **Plugins.** A provider plugin is a jar in the plugins directory, or a directory of jars there.
 * It names its `ProviderFactory` in `META-INF/services/io.plurex.sdk.execution.ProviderFactory`; in
 * a directory, one jar names it. The gateway loads each plugin once, when it starts, and calls its
 * factory to make its provider. The gateway does not start if a plugin cannot be loaded or names no
 * factory and no extension, if two hosts or two venues have the same ID, or if two hosts take the
 * credentials of the same provider. It also does not start if it has no host, no venue and no
 * extension, and every plugin has answered. It then prints what is wrong and exits with status 1.
 * The gateway gives each plugin its settings, which are the gateway's environment variables named
 * `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`, such as `PLUREX_PROVIDER_BINANCE_SPOT_REST_URL`. If you
 * set none of them, it trades on its exchange's production environment.
 * `PLUREX_PROVIDER_<PROVIDER>_ENV` is `prod`, `test` or `demo`; a value the exchange does not have
 * stops the gateway from starting. The paper plugin gets its paper hosts from Plurex Cloud, with a
 * request that carries no key; a gateway without it never calls Plurex Cloud.
 *
 * **Plugins that extend the API.** A plugin need not be a provider. One that names a
 * `GatewayExtension` in `META-INF/services/io.plurex.sdk.gateway.extension.GatewayExtension` adds
 * extra gRPC services. The gateway serves them beside the contract, and its health service reports
 * on them too. The gateway asks the extension for its services once, when it starts, and gives it
 * access to the hosts and venues that the gateway offers. The gateway does not start when an
 * extension cannot make its services, adds none, or adds one with the name of a service the gateway
 * already has.
 *
 * **Starting.** An exchange's plugin lists its host and its venue once it has read the exchange's
 * list of markets. The gateway waits up to 15 seconds for its plugins to answer, and then takes
 * calls. So the first call to a host that is listed does not wait for the host's markets. The lists
 * are read again every hour, in the background.
 *
 * **A provider that cannot be reached.** The gateway does not wait for a plugin that cannot list
 * its hosts or venues, and does not stop because of it. It starts and serves the hosts and venues
 * it has. On standard error it says which plugin is not ready and why. It asks that plugin again
 * after one second, then after longer waits, up to one minute apart. When the plugin answers, the
 * gateway adds its hosts and venues and prints them. Nothing is restarted. A host or venue that is
 * listed stays listed. If a plugin answers late with an ID that another plugin already has, the
 * gateway does not add that plugin's hosts or venues, and says so. A plugin that has not answered a
 * minute after it was asked is not ready either, and is asked again.
 *
 * While a plugin is not ready, a call for a host, a venue or a provider that is not listed fails
 * with `UNAVAILABLE`, and its message names that plugin. Once every plugin has answered, such a
 * call fails with `NOT_FOUND`.
 *
 * **Venue streams.** A venue's stream holds up to 1024 messages for a program that is not keeping
 * up. If the program falls further behind, its stream is ended with `SLOW_CONSUMER`, and the
 * program opens another. A stream that carries on never leaves out a message.
 *
 * **Health.** Once the gateway is listening, the standard gRPC health service answers `SERVING`,
 * for the server as a whole and for each service by name. This means the gateway is serving. It
 * does not mean every provider can be reached: a gateway with a plugin that is not ready is still
 * healthy. Run with the single argument `health`, this program asks a gateway with the same
 * settings whether it is serving, and exits with status 0 if it is and 1 if not. This is what a
 * container's health check runs.
 *
 * **Reflection.** The gateway serves the standard gRPC reflection service, so a tool such as
 * grpcurl can list its services and call them without the contract's files.
 *
 * **Output.** At start it prints to standard output each provider plugin's environment (and its
 * components, where its exchange is split into them), the hosts and venues each plugin found, and
 * the address it serves on. Problems are reported on standard error. No credential is ever printed.
 * On `SIGTERM` or `SIGINT` it stops taking calls, gives calls under way ten seconds to finish,
 * closes its plugins and exits.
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
    System.err.println(
        "The gateway takes no argument other than health. Set it up with environment variables")
    exitProcess(2)
  }
  QuietNameResolution.set()
  quietLogging()
  val running =
      try {
        startGateway(settings)
      } catch (e: GatewayStartException) {
        System.err.println("The gateway did not start: ${e.message}")
        exitProcess(1)
      }
  Runtime.getRuntime().addShutdownHook(Thread({ running.close() }, "gateway-shutdown"))
  // The server's threads are daemon threads, so this wait keeps the gateway running until it is
  // told to stop.
  Thread.currentThread().join()
}

/**
 * Stops SLF4J from warning that it has no logger. The libraries in provider plugins log through
 * SLF4J, and the gateway does not keep those logs. The gateway itself reports what a user needs to
 * know about a failure. If the user has already set this property, it is left as it is.
 */
internal fun quietLogging() {
  if (System.getProperty(SLF4J_VERBOSITY) == null) System.setProperty(SLF4J_VERBOSITY, "ERROR")
}

private const val SLF4J_VERBOSITY = "slf4j.internal.verbosity"
