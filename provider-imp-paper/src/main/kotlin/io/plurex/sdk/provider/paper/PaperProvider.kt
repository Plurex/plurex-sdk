package io.plurex.sdk.provider.paper

import io.grpc.Channel
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.ProviderFactory
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.STREAM_SILENCE_LIMIT
import io.plurex.sdk.execution.contract.RemoteProvider
import io.plurex.sdk.execution.contract.errorDetail
import java.net.ProxySelector
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** Where Plurex Cloud serves the contract for its paper hosts. */
const val PLUREX_CLOUD_HOST = "app.plurex.io"
const val PLUREX_CLOUD_PORT = 443

/**
 * The provider plugin for paper: the paper hosts of Plurex Cloud, each a simulation of an exchange
 * that takes a paper account's API key where the exchange takes its own. A gateway offers them
 * beside its exchanges' hosts, so a program moves between paper and live by changing its
 * credential, at one address.
 *
 * Each host is Plurex Cloud's, reached over the contract: a call is passed on as it was made, with
 * the credential it carried, and Plurex Cloud's answer is passed back. Nothing is simulated here
 * and no credential is kept. The venues a host's markets trade on, and each market's venue and
 * status, are Plurex Cloud's to say: a host or a market it sends without them is
 * `UPSTREAM_FAILURE`, which names what is missing, and nothing is put in their place. What a paper
 * account has of its own, its funds put in and taken out and its fees, is passed on the same way.
 *
 * [PaperProviderFactory] makes it for a gateway: it then reaches Plurex Cloud at
 * [PLUREX_CLOUD_HOST], over TLS, with a channel of its own that it closes when it is closed. Making
 * it calls nobody. Given a channel, it leaves that channel to whoever made it.
 *
 * When the gateway asks for its hosts, this plugin asks Plurex Cloud for them, and sends nothing
 * with the question: no key and no credential. If Plurex Cloud does not answer within [patience],
 * or cannot be reached, this throws [ErrorCodes.UNAVAILABLE] and says which, and the gateway asks
 * again later. Meanwhile the gateway serves its other hosts, and serves the paper hosts once Plurex
 * Cloud has listed them.
 */
class PaperProvider
private constructor(
    channel: Channel,
    private val owned: ManagedChannel?,
    private val patience: Duration,
) : Provider {
  /** The plugin, whose channel leaves by [proxies], or as the JVM is set up to when it is null. */
  constructor(proxies: ProxySelector?) : this(cloud(proxies))

  constructor(channel: Channel, patience: Duration = PATIENCE) : this(channel, null, patience)

  private constructor(owned: ManagedChannel) : this(owned, owned, PATIENCE)

  private val source = RemoteProvider(channel)

  /** Where the channel calls, as it is said when nobody is reached there. */
  private val address: String = channel.authority()

  override suspend fun hosts(): List<ExecutionHost> =
      try {
        withTimeout(patience) { source.hosts() }
      } catch (e: TimeoutCancellationException) {
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.UNAVAILABLE,
                "Plurex Cloud did not list its paper trading hosts within $patience"))
      } catch (e: ExecutionHostException) {
        // A status that is unavailable and carries no error is the channel's own, not an answer.
        if (e.error.code != ErrorCodes.UNAVAILABLE || e.cause?.errorDetail() != null) throw e
        throw ExecutionHostException(
            ExecutionError(ErrorCodes.UNAVAILABLE, "Plurex Cloud cannot be reached at $address"), e)
      }

  override fun close() {
    owned?.shutdownNow()
  }

  private companion object {
    // The gateway asks again, so a try that fails costs little, and a short one is said sooner.
    val PATIENCE = 10.seconds
    val PING_INTERVAL = 20.seconds

    /**
     * A channel to Plurex Cloud. It connects when it is first called. It tells Plurex Cloud it is
     * there every 20 seconds, so that an account's stream on which nothing has happened is not
     * taken for an idle connection by whatever stands between, and gives it up when it has not
     * answered within [STREAM_SILENCE_LIMIT] of what it last said.
     */
    fun cloud(proxies: ProxySelector?): ManagedChannel =
        (if (proxies == null) ManagedChannelBuilder.forAddress(PLUREX_CLOUD_HOST, PLUREX_CLOUD_PORT)
            else through(proxies))
            .useTransportSecurity()
            .keepAliveTime(PING_INTERVAL.inWholeSeconds, TimeUnit.SECONDS)
            .keepAliveTimeout(
                (STREAM_SILENCE_LIMIT - PING_INTERVAL).inWholeSeconds, TimeUnit.SECONDS)
            .build()

    // The factory that replaces this one is registered for the whole process, and this one is for
    // one channel's way out.
    @Suppress("DEPRECATION")
    fun through(proxies: ProxySelector): ManagedChannelBuilder<*> =
        ManagedChannelBuilder.forTarget("$PLUREX_CLOUD_HOST:$PLUREX_CLOUD_PORT")
            .nameResolverFactory(ProxiedAddresses(PLUREX_CLOUD_HOST, PLUREX_CLOUD_PORT, proxies))
  }
}

/** What a gateway finds the paper plugin by. It has no setting. */
class PaperProviderFactory : ProviderFactory {
  override val providerId = "paper"

  override fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider =
      PaperProvider(proxies)
}
