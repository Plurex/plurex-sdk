// Compare a paper host with the host it models: their capabilities, and one market's order rules
// and settings.
//
// Start a gateway that has the paper plugin and the plugin of the exchange that the paper host
// bybit-paper models. This example needs no API key, because reading hosts and markets needs none.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.comparehosts

// region setup
import com.google.protobuf.Message
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.gateway.client.GatewayClient

/**
 * A message as {dotted field name: value}. A field that is false or absent is left out. Lists are
 * sorted.
 */
fun flat(message: Message, prefix: String = ""): Map<String, Any> = buildMap {
  for ((field, value) in message.allFields) {
    val name = prefix + field.name
    when (value) {
      is Message -> putAll(flat(value, "$name."))
      is List<*> -> put(name, value.map { it.toString() }.sorted())
      else -> put(name, value.toString())
    }
  }
}

fun differences(onPaper: Message, onModel: Message): Map<String, Pair<Any?, Any?>> {
  val a = flat(onPaper)
  val b = flat(onModel)
  return (a.keys + b.keys).sorted().filter { a[it] != b[it] }.associateWith { a[it] to b[it] }
}

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  // region compare
  val hosts = gateway.hosts.listHosts(listHostsRequest {}).itemsList.associateBy { it.id }

  val paper = hosts.getValue("bybit-paper")
  val model = hosts.getValue(paper.paper.modelHostId)

  println("Capabilities")
  for ((name, values) in differences(paper.capabilities, model.capabilities)) {
    println("  $name: paper=${values.first} model=${values.second}")
  }

  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }
  val (onPaper, onModel) =
      listOf(paper, model).map { host ->
        gateway.hosts
            .getMarket(
                getMarketRequest {
                  hostId = host.id
                  instrument = btcPerp
                })
            .market
      }

  println("Order rules and settings")
  for ((name, values) in differences(onPaper, onModel)) {
    println("  $name: paper=${values.first} model=${values.second}")
  }
  // endregion

  // Two hosts differ at least in their IDs, and a market differs from another market.
  check(differences(paper, model)["id"] == ("bybit-paper" to paper.paper.modelHostId))
  val spot =
      gateway.hosts
          .getMarket(
              getMarketRequest {
                hostId = model.id
                instrument = instrument {
                  base = "BTC"
                  quote = "USDT"
                  this.spot = InstrumentKt.spot {}
                }
              })
          .market
  check("symbol" in differences(onModel, spot))
  channel.shutdownNow()
}
