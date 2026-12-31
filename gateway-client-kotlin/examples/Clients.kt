// The client's parts, one after another: a first call, a credential on a call, the error of a call
// that fails, and an order submitted to a paper account.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
// environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper. It
// submits one order to the paper account, and cancels it if the host accepts it.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.clients

// region setup
import io.grpc.ManagedChannelBuilder
import io.grpc.StatusException
import io.plurex.sdk.common.v1.InstrumentKt
import io.plurex.sdk.common.v1.OrderSide
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.cancelOrderRequest
import io.plurex.sdk.execution.hosts.v1.copy
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listOpenOrdersRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.gateway.client.ApiKeyCredential
import io.plurex.sdk.gateway.client.ErrorCodes
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import io.plurex.sdk.gateway.client.errorDetail

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  // region first-call
  for (host in gateway.hosts.listHosts(listHostsRequest {}).itemsList) {
    println(host.id)
  }
  // endregion

  // region credential
  val credential =
      ApiKeyCredential("bybit", System.getenv("BYBIT_API_KEY"), System.getenv("BYBIT_API_SECRET"))

  val account = gateway.account(credential)
  for (wallet in account.listWallets(listWalletsRequest {}).itemsList) {
    println("${wallet.asset} ${wallet.available}")
  }
  // endregion

  // region read-error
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
    val error = failed.errorDetail
    if (error != null && error.code == ErrorCodes.NOT_FOUND) {
      println(error.message)
    } else {
      throw failed
    }
  }
  // endregion

  // region submit-order
  val paper =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  val paperAccount = gateway.account(paper)

  try {
    val order =
        paperAccount
            .submitOrder(
                submitOrderRequest {
                  order = newOrder {
                    instrument = instrument {
                      base = "BTC"
                      quote = "USDT"
                      perp = InstrumentKt.perp {}
                    }
                    side = OrderSide.ORDER_SIDE_BUY
                    reduceOnly = false
                    limit =
                        NewOrderKt.limit {
                          size = "0.001"
                          price = "50000"
                          timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
                          postOnly = false
                        }
                  }
                })
            .order
    println("${order.id} ${order.state}")
  } catch (refused: StatusException) {
    val error = refused.errorDetail
    when (error?.code) {
      ErrorCodes.VALIDATION_FAILED ->
          error.issuesList.forEach { println("${it.path}: ${it.message}") }
      ErrorCodes.INSUFFICIENT_FUNDS -> println("the account cannot fund the order")
      else -> println("refused: ${refused.status.code} ${refused.status.description}")
    }
  }
  // endregion

  // If the host accepted the order, it is cancelled: it is the open order of that size and price.
  var open = listOpenOrdersRequest {
    byInstrument =
        ListOpenOrdersRequestKt.byInstrument {
          instrument = instrument {
            base = "BTC"
            quote = "USDT"
            perp = InstrumentKt.perp {}
          }
        }
  }
  while (true) {
    val page = paperAccount.listOpenOrders(open)
    for (order in page.itemsList) {
      if (order.limit.size == "0.001" && order.limit.price == "50000") {
        paperAccount.cancelOrder(
            cancelOrderRequest { byId = CancelOrderRequestKt.byId { orderId = order.id } })
      }
    }
    if (!page.hasNextCursor()) break
    open = open.copy { cursor = page.nextCursor }
  }
  channel.shutdownNow()
}
