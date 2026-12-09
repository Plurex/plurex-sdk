// The paper quickstart: submit a paper order, read it back and cancel it.
//
// Put a paper account's API key in the environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET.
// The account is on the paper host bybit-paper and has funds.
//
// It calls Plurex Cloud at app.plurex.io:443, and needs no gateway. To call a gateway that has the
// paper plugin instead, set PLUREX_GATEWAY to its address.
package io.plurex.sdk.examples.quickstartpaper

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.GetOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.OrderSide
import io.plurex.sdk.execution.hosts.v1.cancelOrderRequest
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.getOrderRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import java.math.BigDecimal
import java.math.RoundingMode

suspend fun main() {
  // The examples that follow go here, inside main.
  // endregion

  fun cloud(): io.grpc.ManagedChannel {
    // region connect
    val channel =
        ManagedChannelBuilder.forAddress("app.plurex.io", 443).useTransportSecurity().build()
    // endregion
    return channel
  }
  // PLUREX_GATEWAY is set where the examples are checked, to call a gateway instead.
  val channel =
      System.getenv("PLUREX_GATEWAY")?.let {
        ManagedChannelBuilder.forTarget(it).usePlaintext().build()
      } ?: cloud()

  // region connect
  val client = GatewayClient(channel)

  for (host in client.hosts.listHosts(listHostsRequest {}).itemsList) {
    println("${host.id} models ${host.paper.modelHostId} provider ${host.providerId}")
  }
  // endregion

  // region rules
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }

  val market =
      client.hosts
          .getMarket(
              getMarketRequest {
                hostId = "bybit-paper"
                instrument = btcPerp
              })
          .market
  val limit = market.orderTypes.limit

  println("status ${market.status.statusCase}")
  println(
      "tick ${limit.price.increment} size step ${limit.size.increment} min size ${limit.size.min}")
  // endregion
  check(market.status.hasOpen())

  // region submit
  val credential =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  val account = client.account(credential)

  val tick = BigDecimal(limit.price.increment)
  val price = BigDecimal("50000").divide(tick, 0, RoundingMode.DOWN).multiply(tick)

  val order =
      account
          .submitOrder(
              submitOrderRequest {
                order = newOrder {
                  instrument = btcPerp
                  side = OrderSide.ORDER_SIDE_BUY
                  reduceOnly = false
                  this.limit =
                      NewOrderKt.limit {
                        size = if (limit.size.hasMin()) limit.size.min else limit.size.increment
                        this.price = price.toPlainString()
                        timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
                        postOnly = false
                      }
                }
              })
          .order

  println("submitted ${order.id} ${order.state}")
  // endregion

  // region read-and-cancel
  val read =
      account
          .getOrder(getOrderRequest { byId = GetOrderRequestKt.byId { orderId = order.id } })
          .order
  println("read ${read.id} ${read.state} ${read.limit.price}")

  account.cancelOrder(cancelOrderRequest { byId = CancelOrderRequestKt.byId { orderId = read.id } })
  // endregion

  check(read.id == order.id && BigDecimal(read.limit.price).compareTo(price) == 0)
  val closed =
      account
          .getOrder(getOrderRequest { byId = GetOrderRequestKt.byId { orderId = order.id } })
          .order
  check(closed.state == io.plurex.sdk.execution.hosts.v1.OrderState.ORDER_STATE_CANCELLED)
  channel.shutdownNow()
}
