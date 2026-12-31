// First calls to a gateway: list its hosts and venues, and read the error of a call that fails.
//
// Start a gateway first. This example needs no API key, because listing hosts and venues needs
// none.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.firstcalls

import io.grpc.ManagedChannelBuilder
import io.grpc.StatusException
import io.plurex.sdk.common.v1.InstrumentKt
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.execution.hosts.v1.Host
import io.plurex.sdk.execution.hosts.v1.copy
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.gateway.client.ErrorCodes
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.errorDetail

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"

  // The gateway runs on your own machine and does not use TLS there, so the channel is plaintext.
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  try {
    val gateway = GatewayClient(channel)

    // A host is an exchange or a broker that holds accounts and executes their orders.
    // A list comes in pages. A page that is not the last has a cursor. Ask again with that cursor
    // for the next page, until a page has none.
    val hosts = mutableListOf<Host>()
    var request = listHostsRequest {}
    while (true) {
      val page = gateway.hosts.listHosts(request)
      hosts += page.itemsList
      if (!page.hasNextCursor()) break
      request = request.copy { cursor = page.nextCursor }
    }

    println("Hosts:")
    for (host in hosts) {
      // A provider is the company or service an API key is held with.
      // providerId names the provider whose API keys work on this host.
      println("  ${host.id} (takes the API keys of ${host.providerId})")
    }

    // A venue is where a market trades and its price forms. You read market data from it.
    println("Venues:")
    for (venue in gateway.venues.listVenues(listVenuesRequest {}).itemsList) {
      println("  ${venue.id}")
    }

    // A call that fails throws StatusException. The gateway puts an error in it, with a code your
    // program can act on and a message for a person to read.
    try {
      gateway.hosts.getMarket(
          getMarketRequest {
            hostId = "bybit"
            instrument = instrument {
              base = "NOSUCHCOIN"
              quote = "USDT"
              spot = InstrumentKt.spot {}
            }
          })
    } catch (failed: StatusException) {
      // No error came with the failure, for example because the gateway is not running.
      val error = failed.errorDetail ?: throw failed
      println("Reading NOSUCHCOIN-USDT on bybit failed: ${error.code}: ${error.message}")
      if (error.code == ErrorCodes.NOT_FOUND) {
        println("The host has no such market.")
      }
    }
  } finally {
    channel.shutdownNow()
  }
}
