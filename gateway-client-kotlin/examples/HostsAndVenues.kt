// Find the venue a host's market trades on, read both statuses, and list the paper hosts.
//
// Start a gateway that has a host's plugin and its venue's first. This example needs no API key,
// because reading hosts, venues and their markets needs none.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.hostsandvenues

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.Host
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.MarketStatus
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.venues.v1.MarketStatus as VenueMarketStatus
import io.plurex.sdk.execution.venues.v1.getMarketRequest as getVenueMarketRequest
import io.plurex.sdk.gateway.client.GatewayClient

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  // region venue-of-market
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }

  // The host's market: how it is traded, and the venue it trades on.
  val hostMarket =
      gateway.hosts
          .getMarket(
              getMarketRequest {
                hostId = "bybit"
                instrument = btcPerp
              })
          .market

  // That venue's market of the same instrument: where its data is read.
  val venueMarket =
      gateway.venues
          .getMarket(
              getVenueMarketRequest {
                venueId = hostMarket.venueId
                instrument = btcPerp
              })
          .market
  // endregion
  check(venueMarket.instrument == hostMarket.instrument)

  // region statuses
  val takesOrders = hostMarket.status.statusCase == MarketStatus.StatusCase.OPEN
  val isTrading = venueMarket.status.statusCase == VenueMarketStatus.StatusCase.TRADING
  // endregion
  check(takesOrders && isTrading)

  // region paper-hosts
  var cursor: String? = null
  do {
    val page = gateway.hosts.listHosts(listHostsRequest { cursor?.let { this.cursor = it } })
    for (host in page.itemsList) {
      if (host.kindCase == Host.KindCase.PAPER) {
        println("${host.id} models ${host.paper.modelHostId}")
      }
    }
    cursor = if (page.hasNextCursor()) page.nextCursor else null
  } while (cursor != null)
  // endregion
  channel.shutdownNow()
}
