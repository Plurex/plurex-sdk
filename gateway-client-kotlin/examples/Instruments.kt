// Build instruments, find a host's markets by instrument, and read what a size means.
//
// Start a gateway first. This example needs no API key, because reading a host's markets needs
// none.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.instruments

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.ContractType
import io.plurex.sdk.execution.hosts.v1.Instrument
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.InstrumentType
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listMarketsRequest
import io.plurex.sdk.gateway.client.GatewayClient

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  // region build
  val spot = instrument {
    base = "BTC"
    quote = "USDT"
    this.spot = InstrumentKt.spot {}
  }
  val perp = instrument {
    base = "BTC"
    quote = "USDT"
    this.perp = InstrumentKt.perp {}
  }
  val inversePerp = instrument {
    base = "BTC"
    quote = "USD"
    perpInv = InstrumentKt.perpInv {}
  }
  val future = instrument {
    base = "BTC"
    quote = "USDT"
    this.future = InstrumentKt.future { expiry = "2027-03-26" }
  }
  val inverseFuture = instrument {
    base = "BTC"
    quote = "USD"
    futureInv = InstrumentKt.futureInv { expiry = "2027-03-26" }
  }
  // endregion

  // region type
  val kind = perp.typeCase // Instrument.TypeCase.PERP
  // endregion
  check(kind == Instrument.TypeCase.PERP)
  check(
      listOf(spot, inversePerp, future, inverseFuture).map { it.typeCase } ==
          listOf(
              Instrument.TypeCase.SPOT,
              Instrument.TypeCase.PERP_INV,
              Instrument.TypeCase.FUTURE,
              Instrument.TypeCase.FUTURE_INV))

  // region find
  val page =
      gateway.hosts.listMarkets(
          listMarketsRequest {
            hostId = "bybit"
            quote = "USDT"
            types += InstrumentType.INSTRUMENT_TYPE_PERP
          })
  for (market in page.itemsList) {
    println("${market.instrument.base} ${market.instrument.quote} ${market.symbol}")
  }
  // endregion
  check(page.itemsList.map { it.instrument } == listOf(perp))

  // region contract-details
  val market =
      gateway.hosts
          .getMarket(
              getMarketRequest {
                hostId = "bybit"
                instrument = inversePerp
              })
          .market
  val details = market.contractDetails
  println(
      "${details.contractType} ${details.contractSize} ${details.contractSizeAsset} " +
          "settles in ${details.settlementAsset}")
  // endregion
  check(details.contractType == ContractType.CONTRACT_TYPE_INVERSE)
  channel.shutdownNow()
}
