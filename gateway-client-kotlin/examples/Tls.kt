// Connect to a gateway that serves TLS, trusting the certificate chain it was given.
//
// Start a gateway that serves TLS at gateway.internal.example:7070, and put its certificate chain
// in tls/chain.pem. This example needs no API key, because listing hosts needs none.
//
// To call a gateway that serves in plaintext instead, set PLUREX_GATEWAY to its address.
package io.plurex.sdk.examples.tls

// region setup
import io.grpc.Grpc
import io.grpc.TlsChannelCredentials
import java.io.File

// endregion

suspend fun main() {
  fun trusting(): io.grpc.ManagedChannel {
    // region setup
    val channel =
        Grpc.newChannelBuilder(
                "gateway.internal.example:7070",
                TlsChannelCredentials.newBuilder().trustManager(File("tls/chain.pem")).build())
            .build()
    // endregion
    return channel
  }
  // PLUREX_GATEWAY is set where the examples are checked, to call a gateway instead.
  val channel =
      System.getenv("PLUREX_GATEWAY")?.let {
        io.grpc.ManagedChannelBuilder.forTarget(it).usePlaintext().build()
      } ?: trusting()

  val hosts =
      io.plurex.sdk.gateway.client
          .GatewayClient(channel)
          .hosts
          .listHosts(io.plurex.sdk.execution.hosts.v1.listHostsRequest {})
  check(hosts.itemsList.isNotEmpty())
  channel.shutdownNow()
}
