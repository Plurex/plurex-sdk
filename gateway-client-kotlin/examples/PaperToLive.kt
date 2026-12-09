// From paper to live: the address, the host ID and the credential are all that a program changes.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
// environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper. It
// reads both accounts and places no order.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.papertolive

// region setup
import io.grpc.Channel
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.Wallet
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.gateway.client.AccountCredential
import io.plurex.sdk.gateway.client.ApiKeyCredential
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential

suspend fun main() {
  // The examples that follow go here, inside main.
  // endregion

  // region swap
  // Paper
  var channel =
      ManagedChannelBuilder.forAddress("app.plurex.io", 443).useTransportSecurity().build()
  var hostId = "bybit-paper"
  var credential: AccountCredential =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  // endregion

  // A channel connects at its first call, so nothing was sent to Plurex Cloud. The paper account
  // is read through the gateway, which is the other address the page gives for it.
  channel.shutdownNow()
  val throughGateway =
      ManagedChannelBuilder.forTarget(System.getenv("PLUREX_GATEWAY") ?: "localhost:7070")
          .usePlaintext()
          .build()
  check(read(throughGateway, hostId, credential).isNotEmpty())
  throughGateway.shutdownNow()

  // region swap
  // Live
  channel =
      ManagedChannelBuilder.forTarget(System.getenv("PLUREX_GATEWAY") ?: "localhost:7070")
          .usePlaintext()
          .build()
  hostId = "bybit"
  credential =
      ApiKeyCredential("bybit", System.getenv("BYBIT_API_KEY"), System.getenv("BYBIT_API_SECRET"))
  // endregion

  check(read(channel, hostId, credential).isNotEmpty())
  channel.shutdownNow()
}

/** Reads a market of the host and the account's wallets, as a program does on either host. */
private suspend fun read(
    channel: Channel,
    hostId: String,
    credential: AccountCredential
): List<Wallet> {
  val gateway = GatewayClient(channel)
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }
  gateway.hosts.getMarket(
      getMarketRequest {
        this.hostId = hostId
        instrument = btcPerp
      })
  return gateway.account(credential).listWallets(listWalletsRequest {}).itemsList
}
