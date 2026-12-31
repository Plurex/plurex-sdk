package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

private fun TriggerOrderSupport.conditions(side: OrderSide): List<TriggerCondition> =
    if (side == OrderSide.BUY) buyConditions else sellConditions

/** The rules for sizing a trigger market order, in the form that a market order has. */
private fun TriggerMarketOrderSpec.asMarket() =
    MarketOrderSpec(sizingSupport, size, notional, options)

private fun MarketOrderOptionSupport.immediate(): MarketOrderTif =
    MarketOrderTif.IOC.takeIf { it in supportedTimeInForce } ?: supportedTimeInForce.first()

/**
 * A trigger market order whose trigger price is away from the market is accepted as it was
 * submitted. It is found live and among the open orders, and is then cancelled. The order would
 * trade if its trigger fired. The trigger is therefore a tenth away from the market, and the check
 * is skipped when the run does not allow orders to trade.
 */
class TriggerMarketOrderCheck(market: Market) :
    TradingCheck("A trigger market order rests and is cancelled in ${market.instrument}", market) {
  override suspend fun perform(context: CheckContext): String =
      with(context) {
        requireTrading()
        val instrument = market.instrument
        val spec =
            market.orderTypes.triggerMarket
                ?: skip(
                    SkipClass.NOT_DECLARED, "$instrument does not declare trigger market orders")
        // The cost is worked out at the trigger price, which can be a tenth above the market.
        val side = fundedSide(market, book(market).ask?.multiply(BigDecimal("1.1")))
        val condition =
            spec.trigger.conditions(side).firstOrNull()
                ?: skip(
                    SkipClass.NOT_DECLARED,
                    "$instrument declares no trigger condition for an order to $side")
        val current = touch(market, side)
        val away = if (condition == TriggerCondition.REF_PRICE_GTE) "1.1" else "0.9"
        val price =
            current
                .multiply(BigDecimal(away))
                .roundTo(spec.trigger.price.increment, RoundingMode.HALF_UP)
        val submitted =
            NewOrder(
                instrument = instrument,
                side = side,
                clientOrderId =
                    clientOrderId().takeIf {
                      host.host.capabilities.submitOrder.supportsClientOrderId
                    },
                reduceOnly = false,
                type =
                    NewOrder.TriggerMarket(
                        sizing(
                            spec.asMarket(),
                            side,
                            price,
                            // An exchange may apply its minimum value at the present price or at
                            // the trigger price, so make the order large enough for both.
                            market.smallestLimitSize(minOf(price, current)),
                            preferNotional = !instrument.isDerivative(),
                            exactly = false),
                        spec.options.immediate(),
                        Trigger(price, condition, spec.trigger.reference())))
        val accepted = submit(submitted)
        toUnwind += accepted.id to null
        ensure(!accepted.closed) {
          "A trigger order set away from the market price was accepted in the state " +
              "${accepted.state}"
        }
        ensureEchoes(submitted, accepted, "as accepted")
        val waiting = awaitResting(accepted.id)
        ensureEchoes(submitted, waiting, "as read")
        ensureListedOpen(waiting, listed = true)
        cancelRested(Rested(submitted, accepted))
        "$side when the price is $condition $price, order ${accepted.id}"
      }
}

/**
 * A trigger order fires, and trades under the ID it was placed with. It is reported as it was
 * submitted, closes with the size it traded, is among the closed orders, and moves the account's
 * position by that size. It is then traded back. The checks of fills and of the order stream
 * include this order, like any other that traded.
 *
 * The trigger is at the touch, so the next trade there fires it. The price can move away first, so
 * an order that has not fired after a while is cancelled, and a new one is placed at the present
 * touch. A host refuses a trigger that the price has already reached. That is not a fault, because
 * the price moved while the order was being placed. If no order fires within the run's patience for
 * triggers, the check is skipped, never passed.
 */
abstract class TriggerFiresCheck(name: String, market: Market) : TradingCheck(name, market) {
  protected abstract val kind: String

  protected abstract fun trigger(): TriggerOrderSupport?

  protected abstract fun CheckContext.type(side: OrderSide, trigger: Trigger): NewOrder.Type

  protected abstract fun Order.keepsItsType(): Boolean

  override suspend fun perform(context: CheckContext): String =
      with(context) {
        requireTrading()
        val instrument = market.instrument
        val support =
            trigger() ?: skip(SkipClass.NOT_DECLARED, "$instrument does not declare $kind")
        val side = fundedSide(market, book(market).ask)
        val conditions = support.conditions(side)
        if (conditions.isEmpty())
            skip(
                SkipClass.NOT_DECLARED,
                "$instrument declares no trigger condition for an order to $side")
        val before = position(market)?.sides()
        val started = TimeSource.Monotonic.markNow()
        var placed = 0
        var refusal: ExecutionHostException? = null
        var attempt = 0
        while (started.elapsedNow() < config.triggerPatience) {
          val condition = conditions[attempt++ % conditions.size]
          val order = atTouch(support, side, condition)
          val accepted =
              try {
                submit(order)
              } catch (e: ExecutionHostException) {
                if (e.error.code != ErrorCodes.REJECTED) throw e
                refusal = e
                delay(pollInterval(config.patience))
                continue
              }
          placed++
          toUnwind += accepted.id to null
          ensureEchoes(order, accepted, "as accepted")
          val fired = awaitFired(accepted.id, ONE_ORDER.coerceAtMost(config.triggerPatience / 2))
          working -= accepted.id
          if (fired == null) {
            ledger.record(accepted.id, instrument, OrderEvent.CREATED, OrderEvent.CANCELLED)
            continue
          }
          return@with holdFired(order, fired, side, before) + ", placed $placed"
        }
        if (placed == 0) refusal?.let { throw it }
        skip(
            SkipClass.CIRCUMSTANCE,
            "The price did not reach the trigger of any of $placed orders in $instrument within " +
                "${config.triggerPatience}")
      }

  private suspend fun CheckContext.atTouch(
      support: TriggerOrderSupport,
      side: OrderSide,
      condition: TriggerCondition,
  ): NewOrder {
    val rising = condition == TriggerCondition.REF_PRICE_GTE
    // A rising price reaches the best ask first, and a falling price reaches the best bid first.
    val price =
        touch(market, if (rising) OrderSide.BUY else OrderSide.SELL)
            .roundTo(support.price.increment, if (rising) RoundingMode.UP else RoundingMode.DOWN)
    return NewOrder(
        instrument = market.instrument,
        side = side,
        clientOrderId =
            clientOrderId().takeIf { host.host.capabilities.submitOrder.supportsClientOrderId },
        reduceOnly = false,
        type = type(side, Trigger(price, condition, support.reference())))
  }

  /**
   * Waits for the order to close, and returns it. If it does not fire [within] this time, cancels
   * it and returns null. An order that fires while it is being cancelled counts as fired.
   */
  private suspend fun CheckContext.awaitFired(orderId: String, within: Duration): Order? {
    val started = TimeSource.Monotonic.markNow()
    while (started.elapsedNow() < within) {
      readOrder(orderId)
          ?.takeIf { it.closed }
          ?.let {
            return it
          }
      delay(pollInterval(config.patience))
    }
    cancelLeft(mutableListOf(orderId))
    return awaitClosed(orderId).takeIf { it.sizeTraded.signum() > 0 }
  }

  private suspend fun CheckContext.holdFired(
      submitted: NewOrder,
      fired: Order,
      side: OrderSide,
      before: Sides?,
  ): String {
    // Like any order, it may trade less than its size, if the book does not have enough.
    ensure(fired.state != OrderState.REJECTED && fired.sizeTraded.signum() > 0) {
      "Order ${fired.id} closed as ${fired.state} with ${fired.sizeTraded} traded"
    }
    ledger.record(fired.id, fired.instrument, OrderEvent.CREATED, OrderEvent.TRADED)
    ensure(fired.keepsItsType()) { "An order of $kind is reported, once fired, as ${fired.type}" }
    ensureEchoes(submitted, fired, "as read once fired")
    ensure((fired.averagePrice?.signum() ?: 1) > 0) {
      "Order ${fired.id} traded at an average price of ${fired.averagePrice}"
    }
    ensureListedClosed(fired)
    if (before != null) {
      val moved = if (side == OrderSide.BUY) fired.sizeTraded else fired.sizeTraded.negate()
      val position =
          awaitPosition("After a $side of ${fired.sizeTraded}, starting from $before") {
            (it.sides().net - before.net).compareTo(moved) == 0
          }
      ledger.recordPositionIds(fired.id, position)
    }
    return "$side ${fired.sizeTraded} at ${fired.averagePrice ?: "a price not reported"}, " +
        "order ${fired.id}"
  }

  private companion object {
    val ONE_ORDER = 15.seconds
  }
}

class TriggerMarketOrderFiresCheck(market: Market) :
    TriggerFiresCheck("A trigger market order fires and trades in ${market.instrument}", market) {
  override val kind = "trigger market orders"

  override fun trigger() = market.orderTypes.triggerMarket?.trigger

  override fun Order.keepsItsType() = type is Order.TriggerMarket

  override fun CheckContext.type(side: OrderSide, trigger: Trigger): NewOrder.Type {
    val spec = market.orderTypes.triggerMarket!!
    return NewOrder.TriggerMarket(
        sizing(
            spec.asMarket(),
            side,
            trigger.price,
            market.withRoomForAFee(
                market.smallestLimitSize(trigger.price), market.orderTypes.limit.size.increment),
            preferNotional = !market.instrument.isDerivative(),
            exactly = false),
        spec.options.immediate(),
        trigger)
  }
}

/** The limit price is past the touch, so the order fills once it fires. */
class TriggerLimitOrderFiresCheck(market: Market) :
    TriggerFiresCheck("A trigger limit order fires and trades in ${market.instrument}", market) {
  override val kind = "trigger limit orders"

  override fun trigger() = market.orderTypes.triggerLimit?.trigger

  override fun Order.keepsItsType() = type is Order.TriggerLimit

  override fun CheckContext.type(side: OrderSide, trigger: Trigger): NewOrder.Type {
    val spec = market.orderTypes.triggerLimit!!
    val price = market.crossingLimitPrice(trigger.price, side)
    val least = market.smallestSize(spec.size, spec.value, price)
    return NewOrder.TriggerLimit(
        size = market.withRoomForAFee(least, spec.size.increment),
        price = price,
        timeInForce =
            LimitOrderTif.GTC.takeIf { it in spec.options.supportedTimeInForce }
                ?: spec.options.supportedTimeInForce.first(),
        postOnly = false,
        trigger = trigger)
  }
}

/**
 * Adds a twentieth to [least] on spot, where a fee can be taken from the asset that is bought. What
 * is left is then still enough to sell back.
 */
private fun Market.withRoomForAFee(least: BigDecimal, increment: BigDecimal): BigDecimal =
    if (instrument.isDerivative()) least
    else least.multiply(BigDecimal("1.05")).roundTo(increment, RoundingMode.UP)

/**
 * The price that a trigger watches. It is the last trade if the market offers a choice that
 * includes it.
 */
private fun TriggerOrderSupport.reference(): TriggerReferencePrice? =
    when (val policy = referencePrice) {
      is TriggerReferencePricePolicy.UserSelectable ->
          TriggerReferencePrice.LAST_TRADE.takeIf { it in policy.prices }
              ?: policy.prices.firstOrNull()
      is TriggerReferencePricePolicy.HostSelected -> null
    }
