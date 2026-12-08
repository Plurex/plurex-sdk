package io.plurex.sdk.gateway

import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostSource
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.hosts.v1.Host as HostP
import io.plurex.sdk.execution.venue.ExecutionVenueSource
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/** Why a gateway did not start. [message] names the plugin at fault. */
class GatewayStartException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * What adds hosts and venues to a gateway: a provider plugin as it was found, with the sources it
 * names in `META-INF/services`: [sources] under `io.plurex.sdk.execution.ExecutionHostSource`, and
 * [venueSources] under `io.plurex.sdk.execution.venue.ExecutionVenueSource`. A plugin names either
 * or both. Closing it closes each source that is [AutoCloseable], and the plugin's class loader.
 */
class Plugin(
    val name: String,
    val sources: List<ExecutionHostSource>,
    val venueSources: List<ExecutionVenueSource> = emptyList(),
    private val loader: URLClassLoader? = null,
) : AutoCloseable {
  override fun close() {
    (sources + venueSources).filterIsInstance<AutoCloseable>().forEach {
      runCatching { it.close() }
    }
    runCatching { loader?.close() }
  }

  companion object {
    /** What the gateway's own class path is called where a plugin is named. */
    const val OWN = "the gateway's own class path"

    /**
     * The plugins of a gateway: its own class path, and each entry of [directory], in the order of
     * their names. A jar is a plugin. So is a directory of jars, for a provider plugin that is not
     * built as one file. Anything else there, and a name that starts with a dot, is not looked at.
     *
     * Each plugin has a class loader of its own whose parent is [own]. So `ExecutionHost`,
     * `ExecutionVenue` and the model are the gateway's classes, as is whatever else the gateway
     * has, and what only the plugin brings is the plugin's and no other plugin sees it.
     *
     * A directory that does not exist holds no plugin. A plugin that cannot be loaded, or that
     * names no source of hosts and none of venues, stops the gateway: whoever mounted it expects
     * what it offers.
     */
    fun find(directory: Path?, own: ClassLoader = Plugin::class.java.classLoader): List<Plugin> {
      val found = mutableListOf<Plugin>()
      try {
        found +=
            Plugin(
                OWN,
                sourcesOf<ExecutionHostSource>(OWN, own, ownOnly = false),
                sourcesOf<ExecutionVenueSource>(OWN, own, ownOnly = false))
        if (directory == null || !directory.isDirectory()) return found
        val entries =
            Files.list(directory).use { it.toList() }.filterNot { it.name.startsWith(".") }
        for (entry in entries.sortedBy { it.name }) {
          val jars =
              when {
                entry.isJar() -> listOf(entry)
                entry.isDirectory() ->
                    Files.list(entry).use { it.toList() }.filter { it.isJar() }.sortedBy { it.name }
                else -> continue
              }
          if (jars.isEmpty()) throw GatewayStartException("The plugin ${entry.name} holds no jar")
          val loader = URLClassLoader(jars.map { it.toUri().toURL() }.toTypedArray(), own)
          val plugin =
              try {
                Plugin(
                    entry.name,
                    sourcesOf<ExecutionHostSource>(entry.name, loader, ownOnly = true),
                    sourcesOf<ExecutionVenueSource>(entry.name, loader, ownOnly = true),
                    loader)
              } catch (e: Throwable) {
                loader.close()
                throw e
              }
          found += plugin
          if (plugin.sources.isEmpty() && plugin.venueSources.isEmpty())
              throw GatewayStartException(
                  "The plugin ${entry.name} names no ExecutionHostSource and no " +
                      "ExecutionVenueSource in META-INF/services")
        }
        return found
      } catch (e: Throwable) {
        found.forEach { it.close() }
        throw e
      }
    }

    private fun Path.isJar() = isRegularFile() && name.endsWith(".jar")

    private inline fun <reified S : Any> sourcesOf(
        plugin: String,
        loader: ClassLoader,
        ownOnly: Boolean,
    ): List<S> =
        try {
          ServiceLoader.load(S::class.java, loader)
              .stream()
              // A plugin's loader also finds what its parent, the gateway, names.
              .filter { !ownOnly || it.type().classLoader === loader }
              .map { it.get() }
              .toList()
        } catch (e: Throwable) {
          if (e is VirtualMachineError) throw e
          // A provider that refuses its settings says why in the cause, which is what is told.
          val why = (e as? ServiceConfigurationError)?.cause?.message ?: e.toString()
          throw GatewayStartException("The plugin $plugin could not be loaded: $why", e)
        }
  }
}

/** One host a gateway offers: the host, as it described itself at start, and where it is from. */
class OfferedHost(
    val execution: ExecutionHost,
    val described: Host,
    val contract: HostP,
    val plugin: String,
)

/**
 * The hosts a gateway offers, by ID and by the provider whose credentials each takes. They are
 * gathered once, at start, and do not change.
 */
class GatewayHosts private constructor(private val byId: Map<String, OfferedHost>) {
  /** Every host, in the order of their IDs. */
  val all: List<OfferedHost> = byId.values.toList()

  private val byProvider: Map<String, OfferedHost> = all.associateBy { it.described.providerId }

  operator fun get(hostId: String): OfferedHost? = byId[hostId]

  /** The one host that takes the credentials of [providerId], which an account call goes to. */
  fun ofProvider(providerId: String): OfferedHost? = byProvider[providerId]

  companion object {
    /**
     * Asks every source of every plugin for its hosts. A plugin that fails to list them, a host
     * whose description the contract cannot carry, two hosts with one ID, and two hosts that take
     * one provider's credentials each stop the gateway, named: a call on an account is routed by
     * its credential's provider alone.
     */
    suspend fun gather(plugins: List<Plugin>): GatewayHosts {
      val rules = ContractRules()
      val byId = sortedMapOf<String, OfferedHost>()
      val byProvider = mutableMapOf<String, OfferedHost>()
      for (plugin in plugins) {
        for (source in plugin.sources) {
          val offered =
              try {
                source.hosts().map { host ->
                  val described = host.host
                  OfferedHost(host, described, described.toContract(), plugin.name)
                }
              } catch (e: CancellationException) {
                throw e
              } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                throw GatewayStartException(
                    "The plugin ${plugin.name} could not list its hosts: $e", e)
              }
          for (host in offered) {
            val faults = rules.broken(host.contract)
            if (faults.isNotEmpty())
                throw GatewayStartException(
                    "The plugin ${plugin.name} describes its host ${host.described.id} in a " +
                        "way the contract cannot carry: " +
                        faults.joinToString("; ") { "${it.path}: ${it.message}" })
            val other = byId.put(host.described.id, host)
            if (other != null)
                throw GatewayStartException(
                    "Two hosts have the ID ${host.described.id}: one from ${other.plugin}, " +
                        "one from ${plugin.name}")
            val sharing = byProvider.put(host.described.providerId, host)
            if (sharing != null)
                throw GatewayStartException(
                    "Two hosts take the credentials of the provider " +
                        "${host.described.providerId}: ${sharing.described.id} from " +
                        "${sharing.plugin}, and ${host.described.id} from ${plugin.name}")
          }
        }
      }
      return GatewayHosts(byId)
    }
  }
}
