package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.Check
import io.plurex.sdk.conformance.CheckContext
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.ensure
import io.plurex.sdk.conformance.expectError
import io.plurex.sdk.conformance.fail
import io.plurex.sdk.conformance.listEvery
import io.plurex.sdk.conformance.restingLimitPrice
import io.plurex.sdk.conformance.skip
import io.plurex.sdk.conformance.smallestLimitSize
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrdersScope
import java.math.BigDecimal
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

private val CLOSED = setOf(OrderState.FILLED, OrderState.CANCELLED, OrderState.REJECTED)

/** Asks [read] until [done] holds of its answer, and returns the last answer either way. */
private suspend fun <T> await(
    within: Duration,
    done: (T) -> Boolean,
    read: suspend () -> T,
): T {
  val started = TimeSource.Monotonic.markNow()
  while (true) {
    val answer = read()
    if (done(answer) || started.elapsedNow() > within) return answer
    delay(200.milliseconds)
  }
}

private fun clientOrderId(): String = "cfm${System.nanoTime().toString(36)}"

/** The side an order can be funded on: a spot account with no quote sells what base it has. */
private suspend fun CheckContext.fundedSide(market: Market): OrderSide =
    when (val state = host.getMarketState(credential, market.instrument)) {
      is MarketState.Spot ->
          if (state.quote.available.signum() == 0 && state.base.available.signum() > 0)
              OrderSide.SELL
          else OrderSide.BUY
      else -> OrderSide.BUY
    }

/**
 * A limit order priced to rest is accepted, found by every read the host supports, cancelled, and
 * then found closed.
 */
class RestingLimitOrderCheck(private val market: Market) :
    Check("A limit order rests and is cancelled in ${market.instrument}", CheckScope.ORDERS) {
  private var left: String? = null

  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val credential = context.credential
    val capabilities = host.host.capabilities
    val instrument = market.instrument
    val options = market.orderTypes.limit.options
    if (LimitOrderTif.GTC !in options.supportedTimeInForce)
        skip("$instrument takes no limit order that rests until cancelled")

    val side = context.fundedSide(market)
    val price = context.restingLimitPrice(market, side)
    val size = market.smallestLimitSize(price)
    val clientId = clientOrderId().takeIf { capabilities.submitOrder.supportsClientOrderId }
    val submitted =
        host.submitOrder(
            credential,
            NewOrder(
                instrument = instrument,
                side = side,
                clientOrderId = clientId,
                reduceOnly = false,
                type = NewOrder.Limit(size, price, LimitOrderTif.GTC, postOnly = false),
            ))
    left = submitted.id

    ensure(submitted.instrument == instrument) {
      "Submitted in $instrument, accepted in ${submitted.instrument}"
    }
    ensure(submitted.side == side) { "Submitted to $side, accepted to ${submitted.side}" }
    ensure(submitted.state !in CLOSED) { "An order priced to rest was accepted ${submitted.state}" }
    ensure(submitted.clientOrderId == null || submitted.clientOrderId == clientId) {
      "Submitted as $clientId, accepted as ${submitted.clientOrderId}"
    }
    val type =
        submitted.type as? Order.Limit ?: fail("A limit order was accepted as ${submitted.type}")
    ensure(type.size.compareTo(size) == 0 && type.price.compareTo(price) == 0) {
      "Submitted $size at $price, accepted ${type.size} at ${type.price}"
    }

    val byId = OrderIdentifier.ById(submitted.id)
    val resting =
        await(context.config.patience, done = { it.state != OrderState.PENDING }) {
          host.getOrder(credential, byId)
        }
    ensure(resting.state == OrderState.LIVE) { "The resting order reads ${resting.state}" }
    ensure(resting.sizeTraded.signum() == 0) {
      "The resting order reads ${resting.sizeTraded} traded"
    }

    if (clientId != null && capabilities.getOrder.supportsByClientOrderId) {
      val found = host.getOrder(credential, OrderIdentifier.ByClientOrderId(clientId))
      ensure(found.id == submitted.id) { "By client order ID the host found ${found.id}" }
    }
    if (clientId != null && capabilities.getOrder.supportsByClientOrderIdForInstrument) {
      val found =
          host.getOrder(
              credential, OrderIdentifier.ByClientOrderIdForInstrument(instrument, clientId))
      ensure(found.id == submitted.id) {
        "By client order ID in $instrument the host found ${found.id}"
      }
    }
    val scopes =
        listOfNotNull(
            OrdersScope.ByInstrument(instrument).takeIf {
              capabilities.listOpenOrders.byInstrument.supported
            },
            OrdersScope.Global.takeIf { capabilities.listOpenOrders.global.supported },
        )
    for (scope in scopes) {
      val open =
          await(
              context.config.patience,
              done = { orders: List<Order> -> orders.any { it.id == submitted.id } }) {
                host.listEvery { host.listOpenOrders(credential, scope, it) }
              }
      ensure(open.any { it.id == submitted.id }) {
        "The resting order is not among the open orders of $scope"
      }
    }

    host.cancelOrder(credential, byId)
    val cancelled =
        await(context.config.patience, done = { it.state in CLOSED }) {
          host.getOrder(credential, byId)
        }
    ensure(cancelled.state == OrderState.CANCELLED) {
      "The cancelled order reads ${cancelled.state}"
    }
    left = null

    for (scope in scopes) {
      val open =
          await(
              context.config.patience,
              done = { orders: List<Order> -> orders.none { it.id == submitted.id } }) {
                host.listEvery { host.listOpenOrders(credential, scope, it) }
              }
      ensure(open.none { it.id == submitted.id }) {
        "The cancelled order is still among the open orders of $scope"
      }
    }
    if (capabilities.listClosedOrders.byInstrument.supported) {
      val query = ClosedOrdersQuery(OrdersScope.ByInstrument(instrument))
      val closed =
          await(
              context.config.patience,
              done = { orders: List<Order> -> orders.any { it.id == submitted.id } }) {
                host.listClosedOrders(credential, query).items
              }
      ensure(closed.any { it.id == submitted.id && it.state == OrderState.CANCELLED }) {
        "The cancelled order is not among the closed orders of $instrument"
      }
    }
    expectError(ErrorCodes.ORDER_ALREADY_CLOSED, "Cancelling a cancelled order") {
      host.cancelOrder(credential, byId)
    }
    return "$side $size at $price, order ${submitted.id}"
  }

  override suspend fun rollback(context: CheckContext) {
    left?.let { context.host.cancelOrder(context.credential, OrderIdentifier.ById(it)) }
  }
}

/** A size off the market's increment is refused as a fault of the request, and no order is left. */
class OrderSizeIncrementCheck(private val market: Market) :
    Check("A size off the increment is refused in ${market.instrument}", CheckScope.ORDERS) {
  override suspend fun perform(context: CheckContext): String {
    val side = context.fundedSide(market)
    val price = context.restingLimitPrice(market, side)
    val increment = market.orderTypes.limit.size.increment
    val size = market.smallestLimitSize(price) + increment.divide(BigDecimal(2))
    expectError(
        ErrorCodes.VALIDATION_FAILED, "A limit order of $size, off an increment of $increment") {
          val accepted =
              context.host.submitOrder(
                  context.credential,
                  NewOrder(
                      instrument = market.instrument,
                      side = side,
                      reduceOnly = false,
                      type = NewOrder.Limit(size, price, LimitOrderTif.GTC, postOnly = false),
                  ))
          context.host.cancelOrder(context.credential, OrderIdentifier.ById(accepted.id))
          "order ${accepted.id}"
        }
    return "$size refused"
  }
}

/** An order the host has never held is not found, and is not taken for a closed one. */
class MissingOrderCheck : Check("An order that does not exist is not found", CheckScope.ORDERS) {
  override suspend fun perform(context: CheckContext): String {
    val missing = context.config.missingOrderId ?: skip("No missing order ID was given")
    val byId = OrderIdentifier.ById(missing)
    expectError(ErrorCodes.ORDER_NOT_FOUND, "Reading order $missing") {
      context.host.getOrder(context.credential, byId)
    }
    expectError(ErrorCodes.ORDER_NOT_FOUND, "Cancelling order $missing") {
      context.host.cancelOrder(context.credential, byId)
    }
    return "$missing not found"
  }
}
