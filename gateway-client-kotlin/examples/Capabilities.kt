// Read what a host, its market and the market's venue declare, and branch on it.
//
// Start a gateway that has a host's plugin and its venue's first. This example needs no API key,
// because reading capabilities needs none.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.capabilities

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.common.v1.Instrument
import io.plurex.sdk.common.v1.InstrumentKt
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.execution.hosts.v1.GetOrderRequest
import io.plurex.sdk.execution.hosts.v1.GetOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.Host
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.getOrderRequest
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.venues.v1.DataSource
import io.plurex.sdk.execution.venues.v1.getMarketRequest as getVenueMarketRequest
import io.plurex.sdk.gateway.client.GatewayClient

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  run {
    val host = gateway.hosts.listHosts(listHostsRequest {}).itemsList.first()

    // region branch
    if (host.id == "bybit") {
      // never: this breaks on the next exchange
    }
    if (host.capabilities.getOrder.supportsByClientOrderId) {
      // read, then branch
    }
    // endregion
  }

  // region find-by-client-order-id
  // The GetOrderRequest this host takes for a client order ID, or null where it takes none.
  fun findByClientOrderId(
      host: Host,
      instrument: Instrument,
      clientOrderId: String,
  ): GetOrderRequest? {
    val can = host.capabilities.getOrder
    if (can.supportsByClientOrderId) {
      return getOrderRequest {
        byClientOrderId = GetOrderRequestKt.byClientOrderId { this.clientOrderId = clientOrderId }
      }
    }
    if (can.supportsByClientOrderIdForInstrument) {
      return getOrderRequest {
        byClientOrderIdForInstrument =
            GetOrderRequestKt.byClientOrderIdForInstrument {
              this.instrument = instrument
              this.clientOrderId = clientOrderId
            }
      }
    }
    return null
  }
  // endregion

  // region market-and-venue
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }
  val host = gateway.hosts.listHosts(listHostsRequest {}).itemsList.first()

  val market =
      gateway.hosts
          .getMarket(
              getMarketRequest {
                hostId = host.id
                instrument = btcPerp
              })
          .market

  val types = market.orderTypes
  val postOnly = types.limit.options.supportsPostOnly
  val hasMarketOrders = types.hasMarket()
  val canSetLeverage =
      host.capabilities.supportsSetMarketLeverage &&
          market.settingSpecs.hasLeverage() &&
          market.settingSpecs.leverage.hasSetEffectScope()
  val alwaysListsUntraded = market.untradedClosedOrdersListed.hasAlways()

  val venueMarket =
      gateway.venues
          .getMarket(
              getVenueMarketRequest {
                venueId = market.venueId
                instrument = btcPerp
              })
          .market

  val data = venueMarket.data
  val streamsTopOfBook = data.hasOrderBookL1() && data.orderBookL1.hasSubscribeSource()
  val madeByTheGateway =
      streamsTopOfBook && data.orderBookL1.subscribeSource == DataSource.DATA_SOURCE_EMULATED
  val hasMarkPrice = data.prices.hasMark() && data.prices.mark.hasGetSource()
  // endregion

  // What the gateway's first host, its BTC perpetual and that market's venue declare.
  val found = findByClientOrderId(host, btcPerp, "grid-buy-0041")
  check(found != null && found.hasByClientOrderId())
  check(postOnly && hasMarketOrders && canSetLeverage && alwaysListsUntraded)
  check(streamsTopOfBook && !madeByTheGateway && hasMarkPrice)
  channel.shutdownNow()
}
