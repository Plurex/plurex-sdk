// The conventions of the contract, each on a real message: optional fields, enums, variants,
// decimals, times and paging.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
// bybit-paper. It reads the account and places no order.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.conventions

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.GetOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.ListFillsRequestKt
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.Order
import io.plurex.sdk.execution.hosts.v1.OrderState
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse
import io.plurex.sdk.execution.hosts.v1.copy
import io.plurex.sdk.execution.hosts.v1.getOrderRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listClosedOrdersRequest
import io.plurex.sdk.execution.hosts.v1.listFillsRequest
import io.plurex.sdk.execution.hosts.v1.listMarketsRequest
import io.plurex.sdk.execution.hosts.v1.listOpenOrdersRequest
import io.plurex.sdk.execution.hosts.v1.subscribeToOrdersRequest
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import java.math.BigDecimal
import java.time.Instant
import kotlinx.coroutines.flow.first

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)

  val credential =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  val account = gateway.account(credential)
  val btcSpot = instrument {
    base = "BTC"
    quote = "USDT"
    spot = InstrumentKt.spot {}
  }
  // The examples that follow go here, inside main.
  // endregion

  val closed =
      account
          .listClosedOrders(
              listClosedOrdersRequest {
                byInstrument = ListClosedOrdersRequestKt.byInstrument { instrument = btcSpot }
              })
          .itemsList
  for (order in closed) {
    // region optional
    if (order.hasAveragePrice()) {
      val average = BigDecimal(order.averagePrice)
      println("${order.id} traded at $average")
    }
    // endregion

    // region enums
    when (order.state) {
      OrderState.ORDER_STATE_FILLED -> println("${order.id} is filled")
      OrderState.ORDER_STATE_PENDING,
      OrderState.ORDER_STATE_LIVE -> {}
      else -> println("${order.id} is closed, or in a state this client does not know")
    }
    // endregion
  }

  val orders = mutableMapOf<String, Order>()
  val message = account.subscribeToOrders(subscribeToOrdersRequest {}).first()
  // region variants
  when (message.messageCase) {
    SubscribeToOrdersResponse.MessageCase.RESET -> {
      orders.clear()
      orders += message.reset.ordersList.associateBy { it.id }
    }
    SubscribeToOrdersResponse.MessageCase.UPDATE ->
        orders[message.update.order.id] = message.update.order
    else -> {} // a variant this client does not know
  }
  // endregion
  check(message.hasReset()) // a stream of orders starts with a reset

  // region request-variant
  val request = getOrderRequest {
    byClientOrderId = GetOrderRequestKt.byClientOrderId { clientOrderId = "my-order-1" }
  }
  // endregion
  check(request.hasByClientOrderId())

  // The variant named global, which Python cannot write as a name, is set as any other here.
  account.listOpenOrders(listOpenOrdersRequest { global = ListOpenOrdersRequestKt.global {} })

  val fills =
      account
          .listFills(
              listFillsRequest {
                byInstrument = ListFillsRequestKt.byInstrument { instrument = btcSpot }
              })
          .itemsList
  for (fill in fills) {
    // region decimals
    val notional = BigDecimal(fill.price) * BigDecimal(fill.size)
    // endregion
    val executedAt = Instant.ofEpochSecond(fill.executedAt.seconds, fill.executedAt.nanos.toLong())
    println("${fill.orderId} traded $notional at $executedAt")
  }

  // region paging
  var markets = listMarketsRequest { hostId = "bybit" }
  while (true) {
    val page = gateway.hosts.listMarkets(markets)
    for (market in page.itemsList) {
      println(market.symbol)
    }
    if (!page.hasNextCursor()) break
    markets = markets.copy { cursor = page.nextCursor }
  }
  // endregion

  channel.shutdownNow()
}
