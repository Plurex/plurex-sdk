// Read the error of a call that fails: its gRPC status, its code and its issues.
//
// Start a gateway first. This example needs no API key. The request it makes breaks a rule of the
// contract, so the client refuses it and it is never sent.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.errors

// region setup
import io.grpc.ManagedChannelBuilder
import io.grpc.StatusException
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.errorDetail

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  // region read-error
  val lowercase = instrument {
    base = "btc"
    quote = "USDT"
    spot = InstrumentKt.spot {}
  }
  try {
    gateway.hosts.getMarket(
        getMarketRequest {
          hostId = "bybit"
          instrument = lowercase
        })
  } catch (refusal: StatusException) {
    // null: the connection failed, or your own deadline passed
    val detail = refusal.errorDetail ?: throw refusal
    println("${refusal.status.code} ${detail.code}")
    detail.issuesList.forEach { println("${it.path} - ${it.message}") }
  }
  // endregion

  val again =
      runCatching {
            gateway.hosts.getMarket(
                getMarketRequest {
                  hostId = "bybit"
                  instrument = lowercase
                })
          }
          .exceptionOrNull() as StatusException
  val detail = checkNotNull(again.errorDetail)
  check(detail.code == io.plurex.sdk.gateway.client.ErrorCodes.VALIDATION_FAILED)
  check(detail.issuesList.map { it.path } == listOf("instrument.base"))
  channel.shutdownNow()
}
