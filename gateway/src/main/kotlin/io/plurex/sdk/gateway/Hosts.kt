package io.plurex.sdk.gateway

import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.ProviderFactory
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.hosts.v1.Host as HostP
import io.plurex.sdk.gateway.extension.GatewayExtension
import java.net.ProxySelector
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * Thrown when a gateway cannot start. [message] says what is wrong, and names the plugin or the
 * setting at fault.
 */
class GatewayStartException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * A plugin that the gateway found, with what it names in `META-INF/services`. A provider plugin
 * names its factory under `io.plurex.sdk.execution.ProviderFactory`, and [providers] are the
 * providers that the factories made. A plugin that extends the API names its [extensions] under
 * `io.plurex.sdk.gateway.extension.GatewayExtension`. A plugin names at least one of the two.
 * Closing it closes each provider, each extension that is [AutoCloseable], and the plugin's class
 * loader.
 */
class Plugin(
    val name: String,
    val providers: List<Provider>,
    val extensions: List<GatewayExtension> = emptyList(),
    private val loader: URLClassLoader? = null,
) : AutoCloseable {
  override fun close() {
    (providers + extensions).filterIsInstance<AutoCloseable>().forEach {
      runCatching { it.close() }
    }
    runCatching { loader?.close() }
  }

  companion object {
    /** The name used in messages for the gateway's own class path, which is treated as a plugin. */
    const val OWN = "the gateway's own class path"

    /**
     * Finds the plugins of a gateway: its own class path, and each entry of [directory], in order
     * of name. A jar is a plugin. A directory of jars is also a plugin, for one that is not built
     * as a single file. Any other entry is ignored, and so is a name that starts with a dot.
     *
     * Each plugin has a separate class loader whose parent is [own]. It uses the gateway's classes
     * for `ExecutionHost`, `ExecutionVenue`, `GatewayExtension`, the model and everything else the
     * gateway has. Classes that only the plugin has are not visible to other plugins.
     *
     * Each factory found is called once to make its provider. It receives the provider's settings,
     * read from [variables], which is the gateway's environment by default, and [proxies], which
     * chooses the routes of its connections. When [proxies] is null, a plugin connects as the JVM
     * is set up to.
     *
     * A directory that does not exist holds no plugins. If a plugin cannot be loaded, or names no
     * factory and no extension, the gateway does not start, because the user expects what that
     * plugin offers.
     */
    fun find(
        directory: Path?,
        own: ClassLoader = Plugin::class.java.classLoader,
        variables: (String) -> String? = System::getenv,
        proxies: ProxySelector? = null,
    ): List<Plugin> {
      val found = mutableListOf<Plugin>()
      try {
        found +=
            loaded(OWN) {
              val extensions = named<GatewayExtension>(own, ownOnly = false)
              val factories = named<ProviderFactory>(own, ownOnly = false)
              Plugin(OWN, made(factories, variables, proxies), extensions)
            }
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
                loaded(entry.name) {
                  val extensions = named<GatewayExtension>(loader, ownOnly = true)
                  val factories = named<ProviderFactory>(loader, ownOnly = true)
                  Plugin(entry.name, made(factories, variables, proxies), extensions, loader)
                }
              } catch (e: Throwable) {
                loader.close()
                throw e
              }
          found += plugin
          if (plugin.providers.isEmpty() && plugin.extensions.isEmpty())
              throw GatewayStartException(
                  "The plugin ${entry.name} names no ProviderFactory and no GatewayExtension in " +
                      "META-INF/services")
        }
        return found
      } catch (e: Throwable) {
        found.forEach { it.close() }
        throw e
      }
    }

    private fun Path.isJar() = isRegularFile() && name.endsWith(".jar")

    /** Makes the provider of each of [factories]. If one fails, those already made are closed. */
    private fun made(
        factories: List<ProviderFactory>,
        variables: (String) -> String?,
        proxies: ProxySelector?,
    ): List<Provider> {
      val made = mutableListOf<Provider>()
      try {
        for (factory in factories) {
          made += factory.create(ProviderSettings(factory.providerId, variables), proxies)
        }
        return made
      } catch (e: Throwable) {
        made.forEach { runCatching { it.close() } }
        throw e
      }
    }

    private inline fun <reified SERVICE : Any> named(
        loader: ClassLoader,
        ownOnly: Boolean,
    ): List<SERVICE> =
        ServiceLoader.load(SERVICE::class.java, loader)
            .stream()
            // A plugin's class loader also finds the services that its parent, the gateway, names.
            // Leave those out.
            .filter { !ownOnly || it.type().classLoader === loader }
            .map { it.get() }
            .toList()

    private fun loaded(plugin: String, load: () -> Plugin): Plugin =
        try {
          load()
        } catch (e: Throwable) {
          if (e is VirtualMachineError) throw e
          // A provider plugin that refuses its settings says why in the exception's message, so
          // show that message.
          val why =
              when (e) {
                is IllegalArgumentException -> e.message
                is ServiceConfigurationError -> e.cause?.message
                else -> null
              } ?: e.toString()
          throw GatewayStartException("The plugin $plugin could not be loaded: $why", e)
        }
  }
}

/**
 * One host that a gateway offers: the host, its description from when it was asked, and the plugin
 * it came from.
 */
class OfferedHost(
    val execution: ExecutionHost,
    val described: Host,
    val contract: HostP,
    val plugin: String,
)

/**
 * The hosts that a gateway offers, by ID and by the provider whose credentials each takes. Hosts
 * are only ever added: [GatewaySources] adds a provider's hosts when the provider answers, and a
 * listed host does not change and is never removed.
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
   * Every host, in the order they were added. Hosts that are added together are in order of ID, and
   * come after every host that was there before. A host never changes its place, and the cursors of
   * `ListHosts` depend on that.
   */
  val all: List<OfferedHost>
    get() = listed.all

  operator fun get(hostId: String): OfferedHost? = listed.byId[hostId]

  /**
   * The one host that takes the credentials of [providerId]. Calls on an account of that provider
   * go to it.
   */
  fun ofProvider(providerId: String): OfferedHost? = listed.byProvider[providerId]

  /**
   * The host that a call asks for, found with [find]. When it is not listed, this throws with
   * `NOT_FOUND`, or with `UNAVAILABLE` while a plugin has yet to list its hosts. [nothing] and
   * [notYet] are the messages for the two cases, as [notListed] describes.
   */
  internal inline fun required(
      nothing: String,
      notYet: String,
      find: GatewayHosts.() -> OfferedHost?
  ): OfferedHost {
    // Read the waiting plugins before looking for the host. A plugin's hosts are listed before it
    // stops waiting. So if no plugin was waiting and the host is still not found, it will not be
    // added later.
    val waiting = waiting()
    return find() ?: throw notListed(nothing, notYet, "hosts", waiting)
  }

  /**
   * Adds all of [offered] and returns null, or adds none and returns the reason. A host is refused
   * when the contract cannot carry its description, when another host has its ID, or when another
   * host takes the credentials of the same provider. The last is refused because a call on an
   * account is routed only by its credential's provider. The reason names the host.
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
