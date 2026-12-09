// Build a credential for an exchange account and for a paper account, call an account with one,
// and choose what each venue is called with.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
// environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. It reads the exchange account and places no order.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.credentials

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineStub
import io.plurex.sdk.execution.venues.v1.listMarketsRequest
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.gateway.client.ApiKeyCredential
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential

suspend fun main() {
  val live =
      ApiKeyCredential("bybit", System.getenv("BYBIT_API_KEY"), System.getenv("BYBIT_API_SECRET"))
  val paper =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))

  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)

  // Every call on this stub carries the credential.
  val account = gateway.account(live)
  val wallets = account.listWallets(listWalletsRequest {}).itemsList
  // The examples that follow go here, inside main.
  // endregion
  check(wallets.isNotEmpty())
  check(gateway.account(paper).listWallets(listWalletsRequest {}).itemsList.isNotEmpty())

  // region venues
  val keys = mapOf("bybit" to live) // your credentials, by provider

  // For each venue you can read, what you make its reads and streams on.
  val readable = mutableMapOf<String, VenueServiceCoroutineStub>()
  for (venue in gateway.venues.listVenues(listVenuesRequest {}).itemsList) {
    val key = keys[venue.credential.providerId]
    when {
      !venue.hasCredential() -> readable[venue.id] = gateway.venues
      key != null -> readable[venue.id] = gateway.venues(key)
      !venue.credential.required -> readable[venue.id] = gateway.venues
      else -> {} // a venue you hold no key for
    }
  }
  // endregion

  val markets = readable.getValue("bybit").listMarkets(listMarketsRequest { venueId = "bybit" })
  check(markets.itemsList.isNotEmpty())
  // A venue that takes no credential ignores one that is sent.
  val withKey = gateway.venues(live).listMarkets(listMarketsRequest { venueId = "bybit" })
  check(withKey.itemsList.isNotEmpty())
  channel.shutdownNow()
}
