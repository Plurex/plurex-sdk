// Follow an account's orders and the postings to its balances on its two streams, reconciling
// with a read when a stream opens. It runs until it is stopped.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
// bybit-paper and has funds. The program places one small market order, so that both streams have
// something to report.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.accountstreams

// region setup
import io.grpc.ManagedChannelBuilder
import io.grpc.Status
import io.grpc.StatusException
import io.plurex.sdk.common.v1.InstrumentKt
import io.plurex.sdk.common.v1.OrderSide
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.execution.hosts.v1.GetOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.MarketOrderTif
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.Order
import io.plurex.sdk.execution.hosts.v1.OrderState
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse
import io.plurex.sdk.execution.hosts.v1.SubscribeToTransactionsResponse
import io.plurex.sdk.execution.hosts.v1.Transaction
import io.plurex.sdk.execution.hosts.v1.getOrderRequest
import io.plurex.sdk.execution.hosts.v1.listTransactionsRequest
import io.plurex.sdk.execution.hosts.v1.marketSizing
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.execution.hosts.v1.subscribeToOrdersRequest
import io.plurex.sdk.execution.hosts.v1.subscribeToTransactionsRequest
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)

  // The credential names the provider and holds the key. The key decides which account a call is
  // for. You give it to a stream once, when you open the stream.
  val credential =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  val account = gateway.account(credential)
  // The examples that follow go here, inside main.
  // endregion

  // region orders
  val open = setOf(OrderState.ORDER_STATE_PENDING, OrderState.ORDER_STATE_LIVE)
  // With one of these statuses, opening the stream again does not help.
  val finalStatuses =
      setOf(
          Status.Code.UNAUTHENTICATED,
          Status.Code.PERMISSION_DENIED,
          Status.Code.UNIMPLEMENTED,
          Status.Code.NOT_FOUND,
      )
  val openOrders = mutableMapOf<String, Order>() // order ID -> Order
  val toRead = mutableSetOf<String>() // the IDs of orders that closed while no stream was open

  suspend fun readClosed(id: String) {
    val request = getOrderRequest { byId = GetOrderRequestKt.byId { orderId = id } }
    try {
      val gone = account.getOrder(request).order
      toRead -= id
      println("while away ${gone.id} ${gone.state}")
    } catch (failed: StatusException) {
      // The other orders are still followed. This one is read again at the next reset, unless the
      // host does not have it.
      println("could not read $id ${failed.status.code}")
      if (failed.status.code == Status.Code.NOT_FOUND) toRead -= id
    }
  }

  suspend fun followOrders() {
    while (true) {
      try {
        account.subscribeToOrders(subscribeToOrdersRequest {}).collect { message ->
          when (message.messageCase) {
            SubscribeToOrdersResponse.MessageCase.RESET -> {
              val held = openOrders.keys.toSet()
              openOrders.clear()
              message.reset.ordersList.forEach { order -> openOrders[order.id] = order }
              toRead += held - openOrders.keys
              for (id in toRead.toList()) readClosed(id)
            }
            SubscribeToOrdersResponse.MessageCase.UPDATE -> {
              val order = message.update.order
              if (order.state in open) openOrders[order.id] = order else openOrders.remove(order.id)
              val change = message.update.change.changeCase.name.lowercase()
              println("$change ${order.id} ${order.state}")
            }
            else -> {}
          }
        }
      } catch (ended: StatusException) {
        if (ended.status.code in finalStatuses) throw ended
        delay(1000)
      }
    }
  }
  // endregion

  // region transactions
  val seen = mutableSetOf<String>() // the IDs of the postings applied

  fun apply(posting: Transaction) {
    if (seen.add(posting.id)) {
      println("${posting.id} ${posting.amount.value} ${posting.amount.asset}")
    }
  }

  suspend fun followTransactions() {
    account.subscribeToTransactions(subscribeToTransactionsRequest {}).collect { message ->
      when (message.messageCase) {
        SubscribeToTransactionsResponse.MessageCase.OPENED -> {
          var from: String? = null
          do {
            val request = listTransactionsRequest { from?.let { cursor = it } }
            val page = account.listTransactions(request)
            page.itemsList.forEach { posting -> apply(posting) }
            from = page.nextCursor.takeIf { page.hasNextCursor() }
          } while (from != null)
        }
        SubscribeToTransactionsResponse.MessageCase.TRANSACTION -> apply(message.transaction)
        else -> {}
      }
    }
  }
  // endregion

  // Buys a little of one market at once: an order for one stream, and its fee for the other.
  suspend fun trade() {
    val btcPerp = instrument {
      base = "BTC"
      quote = "USDT"
      perp = InstrumentKt.perp {}
    }
    account.submitOrder(
        submitOrderRequest {
          order = newOrder {
            instrument = btcPerp
            side = OrderSide.ORDER_SIDE_BUY
            reduceOnly = false
            market =
                NewOrderKt.market {
                  sizing = marketSizing { size = "2" }
                  timeInForce = MarketOrderTif.MARKET_ORDER_TIF_IOC
                }
          }
        })
  }

  // Both streams are followed at once, and the order is placed once they have had time to open.
  coroutineScope {
    launch { followTransactions() }
    launch {
      delay(2000)
      trade()
    }
    followOrders()
  }
}
