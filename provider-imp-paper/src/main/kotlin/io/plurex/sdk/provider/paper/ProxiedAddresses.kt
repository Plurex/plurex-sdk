package io.plurex.sdk.provider.paper

import io.grpc.EquivalentAddressGroup
import io.grpc.HttpConnectProxiedSocketAddress
import io.grpc.NameResolver
import io.grpc.Status
import io.grpc.StatusOr
import io.grpc.SynchronizationContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.Executor

/**
 * The addresses of [host] for a channel that leaves by [proxies]: one for each way listed, in their
 * order. The channel connects to the first it can reach, so the next is tried only when the one
 * before was not reached. A way whose name does not resolve is one that is not reached.
 *
 * gRPC goes through an HTTP proxy or through none. A SOCKS proxy is left out, and when nothing else
 * is listed the channel fails and says so: it never leaves by a way that was not given.
 */
internal class ProxiedAddresses(
    private val host: String,
    private val port: Int,
    private val proxies: ProxySelector,
) : NameResolver.Factory() {
  override fun getDefaultScheme(): String = "proxied"

  override fun newNameResolver(target: URI, args: NameResolver.Args): NameResolver =
      Resolver(
          requireNotNull(args.offloadExecutor) { "The channel has no executor" },
          args.synchronizationContext)

  private inner class Resolver(
      private val executor: Executor,
      private val context: SynchronizationContext,
  ) : NameResolver() {
    private lateinit var listener: Listener2

    override fun getServiceAuthority(): String = "$host:$port"

    override fun start(listener: Listener2) {
      this.listener = listener
      refresh()
    }

    override fun refresh() =
        executor.execute {
          val found =
              try {
                StatusOr.fromValue(addresses())
              } catch (e: Exception) {
                StatusOr.fromStatus(Status.UNAVAILABLE.withDescription(e.message).withCause(e))
              }
          context.execute {
            listener.onResult2(ResolutionResult.newBuilder().setAddressesOrError(found).build())
          }
        }

    override fun shutdown() {}
  }

  private fun addresses(): List<EquivalentAddressGroup> {
    val listed = proxies.select(URI("https", null, host, port, null, null, null))
    var unresolved: UnknownHostException? = null
    val usable =
        listed.mapNotNull { proxy ->
          try {
            when (proxy.type()) {
              Proxy.Type.DIRECT ->
                  InetAddress.getAllByName(host).map { InetSocketAddress(it, port) }
              Proxy.Type.HTTP -> listOf(through(proxy.address() as InetSocketAddress))
              else -> null
            }
          } catch (e: UnknownHostException) {
            unresolved = e
            null
          }
        }
    if (usable.isEmpty())
        throw unresolved ?: IOException("No HTTP proxy, and no direct way, is given to $host")
    return usable.flatten().map { EquivalentAddressGroup(it) }
  }

  private fun through(proxy: InetSocketAddress): SocketAddress =
      HttpConnectProxiedSocketAddress.newBuilder()
          .setTargetAddress(InetSocketAddress.createUnresolved(host, port))
          .setProxyAddress(
              if (proxy.isUnresolved)
                  InetSocketAddress(InetAddress.getByName(proxy.hostString), proxy.port)
              else proxy)
          .build()
}
