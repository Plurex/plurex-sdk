package io.plurex.sdk.execution

import io.plurex.sdk.execution.venue.ExecutionVenue
import java.net.ProxySelector

/**
 * Makes a provider plugin. The plugin names its factory in
 * `META-INF/services/io.plurex.sdk.execution.ProviderFactory`, which is how the gateway finds it.
 * The factory must have a constructor with no arguments, and that constructor must do nothing: it
 * must not open a client or read a setting.
 */
interface ProviderFactory {
  /** The ID of the plugin's provider. The names of the plugin's settings include it. */
  val providerId: String

  /**
   * Makes the plugin with [settings]. This makes no calls. The plugin first calls the exchange when
   * the provider is asked for something. Read every setting here, and read none from anywhere else.
   * If a setting cannot be used, throw an [IllegalArgumentException] that names it.
   *
   * [proxies] chooses the proxy, or the direct connection, for each connection the plugin makes,
   * for its requests and for its streams. It can list several routes for an address. The next route
   * is tried only when the one before could not be reached, so that no request is sent twice. If a
   * route was reached but the connection was lost before an answer came, later requests may try
   * that route after the others. List only routes that the plugin is allowed to use. When [proxies]
   * is null, the plugin connects as the JVM is set up to. `exchangeHttpClient` in
   * `provider-lib-http` makes a client that does all of this.
   */
  fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider
}

/**
 * A running provider plugin, with the hosts and the venues it offers. An exchange's plugin offers
 * one host and one venue, which are both the exchange itself. The paper plugin offers each paper
 * host that Plurex Cloud reports. A plugin that has only hosts, or only venues, does not override
 * the other function.
 *
 * Closing it closes every connection it made and stops everything it runs in the background.
 */
interface Provider : AutoCloseable {
  /**
   * Which of its exchange's environments this plugin connects to, or null for a provider that has
   * no environments. A gateway prints it at start, so that nobody mistakes a demo account for a
   * real one.
   */
  val target: ProviderTarget?
    get() = null

  /**
   * The hosts this provider plugin offers, each able to describe itself. If the plugin already
   * knows its hosts, it answers without calling the exchange, even when the exchange cannot be
   * reached. Markets are loaded by [ExecutionHost.refreshMarkets], and not here.
   *
   * If the plugin gets its hosts from a server, and the server cannot be reached now, throw an
   * exception. The gateway then starts without these hosts, prints the exception's message, and
   * asks again after one second, then after longer waits, up to one minute apart. It does the same
   * when the markets cannot be loaded. Once it has the hosts and their markets, it does not ask
   * again.
   *
   * Answer or throw quickly, both here and when loading the markets. When a gateway starts, it
   * waits up to 15 seconds for both, and then serves without these hosts. It ends any attempt that
   * takes more than a minute, and tries again later.
   */
  suspend fun hosts(): List<ExecutionHost> = emptyList()

  /**
   * The venues this provider plugin offers. The rules for [hosts] apply here too, with
   * [ExecutionVenue.refreshMarkets] to load the markets.
   */
  suspend fun venues(): List<ExecutionVenue> = emptyList()

  override fun close() {}
}
