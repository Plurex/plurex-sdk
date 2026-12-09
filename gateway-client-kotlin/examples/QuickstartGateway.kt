// The gateway quickstart: list a gateway's hosts and venues, read an order book with no key, then
// call an exchange account and a paper account.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
// environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.quickstartgateway

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.venues.v1.getOrderBookL2Request
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.gateway.client.ApiKeyCredential
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  // region list
  for (host in gateway.hosts.listHosts(listHostsRequest {}).itemsList) {
    println("host ${host.id} provider ${host.providerId} venues ${host.venueIdsList}")
  }

  for (venue in gateway.venues.listVenues(listVenuesRequest {}).itemsList) {
    println("venue ${venue.id} takes a credential: ${venue.hasCredential()}")
  }
  // endregion

  // region order-book
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }

  val book =
      gateway.venues
          .getOrderBookL2(
              getOrderBookL2Request {
                venueId = "bybit"
                instrument = btcPerp
              })
          .orderBook
  println("best bid ${book.bidsList[0].price} best ask ${book.asksList[0].price}")
  // endregion

  // region account
  val bybit =
      ApiKeyCredential("bybit", System.getenv("BYBIT_API_KEY"), System.getenv("BYBIT_API_SECRET"))
  val account = gateway.account(bybit)

  for (wallet in account.listWallets(listWalletsRequest {}).itemsList) {
    println("${wallet.asset} ${wallet.total} ${wallet.available}")
  }
  // endregion

  // region paper
  val paper =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  val wallets = gateway.account(paper).listWallets(listWalletsRequest {}).itemsList
  // endregion

  check(wallets.isNotEmpty())
  channel.shutdownNow()
}
