package io.plurex.sdk.execution

import io.plurex.sdk.execution.venue.ExecutionVenue
import java.net.ProxySelector

/**
 * What a provider plugin is found by: it names its factory in
 * `META-INF/services/io.plurex.sdk.execution.ProviderFactory`. The factory has a constructor with
 * no argument, and making it does nothing: it opens no client and reads no setting.
 */
interface ProviderFactory {
  /** The ID of the provider whose plugin this is, which is what its settings are named by. */
  val providerId: String

  /**
   * Makes the plugin, set up as [settings] say. It calls nobody: the exchange is first called when
   * the provider is asked for something. Throw an [IllegalArgumentException] that names the setting
   * when a setting cannot be used. The plugin reads every setting here, and none from anywhere
   * else.
   *
   * [proxies] says how each connection the plugin makes leaves, for its requests and for its
   * streams. When it lists several ways for an address, the next is tried only when the one before
   * was not reached, so that no request is sent twice. A way that was reached and then lost before
   * it answered may be tried after the others from then on, so list only ways the plugin may leave
   * by. It is null when there is nothing to say: the plugin then connects as the JVM is set up to.
   * `exchangeHttpClient` of `provider-lib-http` makes a client that does all of this.
   */
  fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider
}

/**
 * A provider plugin at work: the hosts and the venues it offers. An exchange's plugin offers one
 * host and one venue, the exchange itself; the paper plugin offers each paper host Plurex Cloud
 * reports. A plugin that has only hosts, or only venues, leaves the other as it is.
 *
 * Closing it closes every connection it made and ends what it runs in the background.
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
   * The hosts this provider plugin offers, each able to describe itself. A plugin that knows its
   * hosts answers without calling anybody, whether or not their exchange can be reached: the
   * markets are loaded by [ExecutionHost.refreshMarkets], and not here.
   *
   * Throw an exception when the hosts are listed by a server that cannot be reached now. The
   * gateway asks again later, as it does when the markets cannot be loaded: it starts without these
   * hosts, prints the exception's message, and tries again after one second, then after longer
   * waits, up to one minute apart. It does not ask again once it has an answer and its markets.
   *
   * Answer or throw quickly, and the same for loading the markets. A gateway that starts waits up
   * to 15 seconds for both before it serves without these hosts. It ends a try that takes more than
   * a minute, and tries again later.
   */
  suspend fun hosts(): List<ExecutionHost> = emptyList()

  /**
   * The venues this provider plugin offers. The same holds for them as for [hosts], with
   * [ExecutionVenue.refreshMarkets].
   */
  suspend fun venues(): List<ExecutionVenue> = emptyList()

  override fun close() {}
}
