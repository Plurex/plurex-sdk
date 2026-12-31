package io.plurex.sdk.provider.paper

import io.grpc.Channel
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.Credential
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

/** The address where Plurex Cloud serves its paper hosts. */
const val PLUREX_CLOUD_HOST = "app.plurex.io"
const val PLUREX_CLOUD_PORT = 443

/** How every paper account's API key starts. */
const val PAPER_KEY_PREFIX = "plxp_"

/**
 * The provider plugin for paper trading. It offers the paper hosts of Plurex Cloud. Each one
 * simulates an exchange, and takes a paper account's API key in place of the exchange's own key. A
 * gateway offers them next to its exchange hosts at the same address, so a program switches between
 * paper and live by changing its credential.
 *
 * Each host runs on Plurex Cloud and is reached over the contract. A call is forwarded unchanged
 * with its credential, and Plurex Cloud's answer is returned. This plugin simulates nothing and
 * stores no credential. Plurex Cloud supplies the venues of a host, and the venue and status of
 * each market. If one of these is missing, the call fails with `UPSTREAM_FAILURE` and names what is
 * missing. No default is used. The functions that only a paper account has are forwarded in the
 * same way: adding and withdrawing funds, and its fees.
 *
 * A paper account's API key starts with [PAPER_KEY_PREFIX], and no exchange's key does. A call with
 * any other key is refused here with [ErrorCodes.INVALID_CREDENTIAL], so that an exchange's key
 * given by mistake is never sent to Plurex Cloud.
 *
 * [PaperProviderFactory] creates the plugin for a gateway. That plugin connects to
 * [PLUREX_CLOUD_HOST] over TLS, on its own channel, and closes the channel in [close]. A plugin
 * that is given a channel does not close it. Creating the plugin sends no request.
 *
 * When the gateway asks for its hosts, this plugin requests them from Plurex Cloud. That request
 * carries no key and no credential. If Plurex Cloud cannot be reached, or does not answer within
 * [patience], this throws [ErrorCodes.UNAVAILABLE] with the reason, and the gateway tries again
 * later. Until then the gateway serves its other hosts. It serves the paper hosts once Plurex Cloud
 * has listed them.
 */
class PaperProvider
private constructor(
    channel: Channel,
    private val owned: ManagedChannel?,
    private val patience: Duration,
) : Provider {
  /**
   * Creates the plugin with a channel that uses [proxies]. If that is null, the JVM's own proxy
   * settings apply.
   */
  constructor(proxies: ProxySelector?) : this(cloud(proxies))

  constructor(channel: Channel, patience: Duration = PATIENCE) : this(channel, null, patience)

  private constructor(owned: ManagedChannel) : this(owned, owned, PATIENCE)

  private val source = RemoteProvider(channel, ::requirePaperKey)

  /** The address of the channel, for the error when Plurex Cloud cannot be reached. */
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
        // An unavailable status without error details comes from the channel itself, and is not an
        // answer from Plurex Cloud.
        if (e.error.code != ErrorCodes.UNAVAILABLE || e.cause?.errorDetail() != null) throw e
        throw ExecutionHostException(
            ExecutionError(ErrorCodes.UNAVAILABLE, "Plurex Cloud cannot be reached at $address"), e)
      }

  override fun close() {
    owned?.shutdownNow()
  }

  private companion object {
    // The gateway retries, so a failed attempt costs little, and a short limit reports the failure
    // sooner.
    val PATIENCE = 10.seconds
    val PING_INTERVAL = 20.seconds

    /**
     * A channel to Plurex Cloud. It connects on its first call. It sends a ping every 20 seconds,
     * so that nothing on the network path closes a quiet account stream as an idle connection. If
     * no answer arrives, the connection is dropped once [STREAM_SILENCE_LIMIT] has passed since the
     * last message.
     */
    fun cloud(proxies: ProxySelector?): ManagedChannel =
        (if (proxies == null) ManagedChannelBuilder.forAddress(PLUREX_CLOUD_HOST, PLUREX_CLOUD_PORT)
            else through(proxies))
            .useTransportSecurity()
            .keepAliveTime(PING_INTERVAL.inWholeSeconds, TimeUnit.SECONDS)
            .keepAliveTimeout(
                (STREAM_SILENCE_LIMIT - PING_INTERVAL).inWholeSeconds, TimeUnit.SECONDS)
            .build()

    // The replacement for this deprecated method registers a factory for the whole process. This
    // factory must apply to one channel only, because it holds that channel's proxies.
    @Suppress("DEPRECATION")
    fun through(proxies: ProxySelector): ManagedChannelBuilder<*> =
        ManagedChannelBuilder.forTarget("$PLUREX_CLOUD_HOST:$PLUREX_CLOUD_PORT")
            .nameResolverFactory(ProxiedAddresses(PLUREX_CLOUD_HOST, PLUREX_CLOUD_PORT, proxies))
  }
}

private fun requirePaperKey(credential: Credential) {
  if (credential !is Credential.ApiKey || !credential.key.startsWith(PAPER_KEY_PREFIX))
      throw ExecutionHostException(
          ExecutionError(
              ErrorCodes.INVALID_CREDENTIAL,
              "The key for ${credential.providerId} is not a paper account's: " +
                  "a paper API key starts with $PAPER_KEY_PREFIX"))
}

/** The factory through which a gateway finds the paper plugin. It has no settings. */
class PaperProviderFactory : ProviderFactory {
  override val providerId = "paper"

  override fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider =
      PaperProvider(proxies)
}
