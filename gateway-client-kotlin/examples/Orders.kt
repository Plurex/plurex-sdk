// Place, find and cancel orders, and recover when a submit has no clear outcome.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
// bybit-paper and has funds.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.orders

// region setup
import io.grpc.ManagedChannelBuilder
import io.grpc.Status
import io.grpc.StatusException
import io.plurex.sdk.common.v1.InstrumentKt
import io.plurex.sdk.common.v1.OrderSide
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.execution.hosts.v1.CancelAllOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.CancelOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.CancelResult
import io.plurex.sdk.execution.hosts.v1.GetOrderRequest
import io.plurex.sdk.execution.hosts.v1.GetOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.MarketOrderTif
import io.plurex.sdk.execution.hosts.v1.MarketStatus
import io.plurex.sdk.execution.hosts.v1.NewOrder
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.Order
import io.plurex.sdk.execution.hosts.v1.TriggerCondition
import io.plurex.sdk.execution.hosts.v1.TriggerReferencePrice
import io.plurex.sdk.execution.hosts.v1.cancelAllOrdersRequest
import io.plurex.sdk.execution.hosts.v1.cancelOrderRequest
import io.plurex.sdk.execution.hosts.v1.cancelOrdersRequest
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.getOrderRequest
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listOpenOrdersRequest
import io.plurex.sdk.execution.hosts.v1.marketSizing
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.execution.hosts.v1.trigger
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)

  // The credential names the provider and holds the key. It is all that says which account a call
  // is for.
  val credential =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  val account = gateway.account(credential)
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }
  // The examples that follow go here, inside main.
  // endregion

  // region rules
  val market =
      gateway.hosts
          .getMarket(
              getMarketRequest {
                hostId = "bybit-paper"
                instrument = btcPerp
              })
          .market
  check(market.status.statusCase == MarketStatus.StatusCase.OPEN)

  val rules = market.orderTypes.limit
  val tick = BigDecimal(rules.price.increment)
  // An example price, put on the market's tick.
  val price = BigDecimal("58000.123").divide(tick, 0, RoundingMode.DOWN).multiply(tick)
  // The least size, where the host publishes one.
  val size = if (rules.size.hasMin()) rules.size.min else rules.size.increment
  val postOnly = rules.options.supportsPostOnly
  check(LimitOrderTif.LIMIT_ORDER_TIF_GTC in rules.options.supportedTimeInForceList)
  // endregion

  // region submit-limit
  val order =
      account
          .submitOrder(
              submitOrderRequest {
                order = newOrder {
                  instrument = btcPerp
                  side = OrderSide.ORDER_SIDE_BUY
                  reduceOnly = false
                  clientOrderId = "grid-buy-0041"
                  limit =
                      NewOrderKt.limit {
                        this.size = size
                        this.price = price.toPlainString()
                        timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
                        this.postOnly = postOnly
                      }
                }
              })
          .order
  println("${order.id} ${order.state}")
  // endregion

  // region market-by-notional
  val btcSpot = instrument {
    base = "BTC"
    quote = "USDT"
    spot = InstrumentKt.spot {}
  }
  val buy250Usdt = newOrder {
    instrument = btcSpot
    side = OrderSide.ORDER_SIDE_BUY
    reduceOnly = false
    this.market =
        NewOrderKt.market {
          sizing = marketSizing { notional = "250" }
          timeInForce = MarketOrderTif.MARKET_ORDER_TIF_IOC
        }
  }
  // endregion

  // region trigger-market
  val stop = newOrder {
    instrument = btcPerp
    side = OrderSide.ORDER_SIDE_SELL
    reduceOnly = true
    clientOrderId = "stop-0042"
    triggerMarket =
        NewOrderKt.triggerMarket {
          sizing = marketSizing { this.size = "0.010" }
          timeInForce = MarketOrderTif.MARKET_ORDER_TIF_IOC
          trigger = trigger {
            this.price = "64900"
            condition = TriggerCondition.TRIGGER_CONDITION_REF_PRICE_LTE
            reference = TriggerReferencePrice.TRIGGER_REFERENCE_PRICE_MARK
          }
        }
  }
  // endregion

  // region find
  val found =
      account
          .getOrder(
              getOrderRequest {
                byClientOrderId =
                    GetOrderRequestKt.byClientOrderId { clientOrderId = "grid-buy-0041" }
              })
          .order
  // endregion
  check(found.id == order.id)

  // region open-orders
  val request = listOpenOrdersRequest {
    byInstrument = ListOpenOrdersRequestKt.byInstrument { instrument = btcPerp }
  }
  for (open in account.listOpenOrders(request).itemsList) {
    println("${open.id} ${open.state} ${open.sizeTraded}")
  }
  // endregion

  // region cancel
  account.cancelOrder(
      cancelOrderRequest { byId = CancelOrderRequestKt.byId { orderId = order.id } })

  val results =
      account
          .cancelOrders(
              cancelOrdersRequest {
                byClientOrderIds =
                    CancelOrdersRequestKt.byClientOrderIds {
                      clientOrderIds += listOf("grid-buy-0041", "grid-buy-0042")
                    }
              })
          .resultsList
  for (result in results) {
    if (result.resultCase == CancelResult.ResultCase.FAILED) {
      println("${result.identifier} ${result.failed.error.code}")
    }
  }

  account.cancelAllOrders(
      cancelAllOrdersRequest {
        byInstrument = CancelAllOrdersRequestKt.byInstrument { instrument = btcPerp }
      })
  // endregion

  // region submit-and-reconcile
  val unclear =
      setOf(
          Status.Code.UNAVAILABLE, // UNAVAILABLE
          Status.Code.DEADLINE_EXCEEDED, // UPSTREAM_TIMEOUT, or your own deadline
          Status.Code.UNKNOWN, // UPSTREAM_FAILURE
          Status.Code.INTERNAL, // UNEXPECTED_ERROR
          Status.Code.CANCELLED, // the call was cut off before its answer
      )
  val host = gateway.hosts.listHosts(listHostsRequest {}).itemsList.first { it.id == "bybit-paper" }

  // The order may have been placed. Do not submit it again before you know.
  class OutcomeUnknown(clientOrderId: String) : Exception(clientOrderId)

  // The request this host takes to find an order by its client order ID.
  fun lookup(order: NewOrder): GetOrderRequest {
    val can = host.capabilities.getOrder
    return when {
      can.supportsByClientOrderId ->
          getOrderRequest {
            byClientOrderId =
                GetOrderRequestKt.byClientOrderId { clientOrderId = order.clientOrderId }
          }
      can.supportsByClientOrderIdForInstrument ->
          getOrderRequest {
            byClientOrderIdForInstrument =
                GetOrderRequestKt.byClientOrderIdForInstrument {
                  instrument = order.instrument
                  clientOrderId = order.clientOrderId
                }
          }
      else -> error("This host cannot find an order by its client order ID")
    }
  }

  // Submits an order that has a client order ID, and answers with the order. A state of
  // REJECTED with a sizeTraded of zero means that it was not placed. A StatusException means that
  // it was refused.
  suspend fun submit(newOrder: NewOrder, looks: Int = 5): Order {
    val request = lookup(newOrder)
    try {
      return account
          .withDeadlineAfter(10, TimeUnit.SECONDS)
          .submitOrder(submitOrderRequest { this.order = newOrder })
          .order
    } catch (failed: StatusException) {
      if (failed.status.code !in unclear) throw failed // refused: it was not placed
    }
    repeat(looks) { look ->
      delay(1000L shl look)
      try {
        return account.withDeadlineAfter(10, TimeUnit.SECONDS).getOrder(request).order
      } catch (failed: StatusException) {
        // Whatever the lookup failed with, it says nothing about the order. Look again.
        println("lookup failed: ${failed.status.code}")
      }
    }
    throw OutcomeUnknown(newOrder.clientOrderId)
  }
  // endregion

  // The order types that are only built above are built as the contract has them.
  check(buy250Usdt.hasMarket() && stop.hasTriggerMarket())

  val placed =
      submit(
          newOrder {
            instrument = btcPerp
            side = OrderSide.ORDER_SIDE_BUY
            reduceOnly = false
            clientOrderId = "grid-buy-0043"
            limit =
                NewOrderKt.limit {
                  this.size = size
                  this.price = price.toPlainString()
                  timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
                  this.postOnly = postOnly
                }
          })
  println("placed ${placed.id}")
  account.cancelOrder(
      cancelOrderRequest { byId = CancelOrderRequestKt.byId { orderId = placed.id } })
  channel.shutdownNow()
}
