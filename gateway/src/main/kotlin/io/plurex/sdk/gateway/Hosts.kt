package io.plurex.sdk.gateway

import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostSource
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.hosts.v1.Host as HostP
import io.plurex.sdk.execution.venue.ExecutionVenueSource
import io.plurex.sdk.gateway.extension.GatewayExtension
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/** Why a gateway did not start. [message] names the plugin at fault. */
class GatewayStartException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * What adds to a gateway: a plugin as it was found, with what it names in `META-INF/services`. A
 * provider plugin names [sources] under `io.plurex.sdk.execution.ExecutionHostSource`,
 * [venueSources] under `io.plurex.sdk.execution.venue.ExecutionVenueSource`, or both. A plugin that
 * extends the API names [extensions] under `io.plurex.sdk.gateway.extension.GatewayExtension`. A
 * plugin names at least one of the three. Closing it closes each of them that is [AutoCloseable],
 * and the plugin's class loader.
 */
class Plugin(
    val name: String,
    val sources: List<ExecutionHostSource>,
    val venueSources: List<ExecutionVenueSource> = emptyList(),
    val extensions: List<GatewayExtension> = emptyList(),
    private val loader: URLClassLoader? = null,
) : AutoCloseable {
  override fun close() {
    (sources + venueSources + extensions).filterIsInstance<AutoCloseable>().forEach {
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
     * `ExecutionVenue`, `GatewayExtension` and the model are the gateway's classes, as is whatever
     * else the gateway has, and what only the plugin brings is the plugin's and no other plugin
     * sees it.
     *
     * A directory that does not exist holds no plugin. A plugin that cannot be loaded, or that
     * names no source of hosts, none of venues and no extension, stops the gateway: whoever mounted
     * it expects what it offers.
     */
    fun find(directory: Path?, own: ClassLoader = Plugin::class.java.classLoader): List<Plugin> {
      val found = mutableListOf<Plugin>()
      try {
        found +=
            Plugin(
                OWN,
                sourcesOf<ExecutionHostSource>(OWN, own, ownOnly = false),
                sourcesOf<ExecutionVenueSource>(OWN, own, ownOnly = false),
                sourcesOf<GatewayExtension>(OWN, own, ownOnly = false))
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
                    sourcesOf<GatewayExtension>(entry.name, loader, ownOnly = true),
                    loader)
              } catch (e: Throwable) {
                loader.close()
                throw e
              }
          found += plugin
          if (plugin.sources.isEmpty() &&
              plugin.venueSources.isEmpty() &&
              plugin.extensions.isEmpty())
              throw GatewayStartException(
                  "The plugin ${entry.name} names no ExecutionHostSource, no " +
                      "ExecutionVenueSource and no GatewayExtension in META-INF/services")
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

/** One host a gateway offers: the host, as it described itself when asked, and where it is from. */
class OfferedHost(
    val execution: ExecutionHost,
    val described: Host,
    val contract: HostP,
    val plugin: String,
)

/**
 * The hosts a gateway offers, by ID and by the provider whose credentials each takes. They only
 * grow: the hosts of a source are added when it answers, which [GatewaySources] sees to, and a host
 * that is listed does not change and does not leave.
 */
class GatewayHosts
internal constructor(@PublishedApi internal val waiting: () -> List<Waiting> = { emptyList() }) {
  private class Listed(
      val all: List<OfferedHost>,
      val byId: Map<String, OfferedHost>,
      val byProvider: Map<String, OfferedHost>,
  )

  private val rules = ContractRules()
  @Volatile private var listed = Listed(emptyList(), emptyMap(), emptyMap())

  /**
   * Every host, in the order they were added: the hosts of one addition are in the order of their
   * IDs, and come after every host that was there before. A host keeps its place, which is what a
   * cursor of `ListHosts` counts on.
   */
  val all: List<OfferedHost>
    get() = listed.all

  operator fun get(hostId: String): OfferedHost? = listed.byId[hostId]

  /** The one host that takes the credentials of [providerId], which an account call goes to. */
  fun ofProvider(providerId: String): OfferedHost? = listed.byProvider[providerId]

  /**
   * The host a call asks for, which [find] looks up. One that is not listed is refused, and
   * [nothing] says what is not there: with `NOT_FOUND`, or with `UNAVAILABLE` while a plugin has
   * yet to list its hosts, as [notListed] says.
   */
  internal inline fun required(
      nothing: String,
      notYet: String,
      find: GatewayHosts.() -> OfferedHost?
  ): OfferedHost {
    // Who is waiting is read first: a host is listed before its plugin stops waiting, so a host
    // that is not found once nobody was waiting is not coming.
    val waiting = waiting()
    return find() ?: throw notListed(nothing, notYet, "hosts", waiting)
  }

  /**
   * Adds [offered], all of them or none, and answers null; or adds nothing and answers why. A host
   * whose description the contract cannot carry, a host with the ID of another, and a host that
   * takes the credentials of the provider of another are each refused, named: a call on an account
   * is routed by its credential's provider alone.
   */
  @Synchronized
  internal fun add(offered: List<OfferedHost>): String? {
    val byId = listed.byId.toMutableMap()
    val byProvider = listed.byProvider.toMutableMap()
    for (host in offered) {
      val faults = rules.broken(host.contract)
      if (faults.isNotEmpty())
          return "The plugin ${host.plugin} describes its host ${host.described.id} in a way " +
              "the contract cannot carry: " +
              faults.joinToString("; ") { "${it.path}: ${it.message}" }
      val other = byId.put(host.described.id, host)
      if (other != null)
          return "Two hosts have the ID ${host.described.id}: one from ${other.plugin}, one " +
              "from ${host.plugin}"
      val sharing = byProvider.put(host.described.providerId, host)
      if (sharing != null)
          return "Two hosts take the credentials of the provider ${host.described.providerId}: " +
              "${sharing.described.id} from ${sharing.plugin}, and ${host.described.id} from " +
              host.plugin
    }
    listed = Listed(listed.all + offered.sortedBy { it.described.id }, byId, byProvider)
    return null
  }
}
