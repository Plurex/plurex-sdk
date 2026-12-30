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

/** A trigger market order's sizing is said as a market order's is. */
private fun TriggerMarketOrderSpec.asMarket() =
    MarketOrderSpec(sizingSupport, size, notional, options)

private fun MarketOrderOptionSupport.immediate(): MarketOrderTif =
    MarketOrderTif.IOC.takeIf { it in supportedTimeInForce } ?: supportedTimeInForce.first()

/**
 * A trigger market order whose trigger price is away from the market is accepted as it was
 * submitted, found working and among the open orders, and cancelled. It would trade if its trigger
 * fired, so the trigger is a tenth away, and no run places one that may not let an order trade.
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
        // What it may cost is told by its trigger, which can be a tenth above the market.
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
                            // An exchange may hold a market order's value at today's price to its
                            // minimum, or at the trigger, so it is enough at both.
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
 * A trigger order fires, and trades under the ID it was placed with: it is reported as it was
 * submitted, closes with what it traded, is among the closed orders, and moves the account's
 * position by what it traded. It is then traded back. The checks of fills and of the order stream
 * hold the host to it as they do to every order that traded.
 *
 * The trigger is at the touch, so the next trade there fires it. The price can move away first, so
 * an order that has not fired in a while is cancelled and placed at the touch as it is then. A host
 * refuses a trigger that is already reached, which is no fault: the price moved as it was placed.
 * When none fires within the run's patience for it the check is skipped, never passed.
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
    // The touch a rising price comes to is the best ask, and a falling one the best bid.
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
   * The order once it has closed, or null when it did not fire [within] this long and was
   * cancelled. One that fires as it is cancelled has fired.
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
    // It may find less than its size in the book, as any order that trades may.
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

/** The limit is through the touch, so the order fills once it fires. */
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
 * [least] with a twentieth more on spot, where a fee can be taken from what is bought, so that what
 * is left can be sold back.
 */
private fun Market.withRoomForAFee(least: BigDecimal, increment: BigDecimal): BigDecimal =
    if (instrument.isDerivative()) least
    else least.multiply(BigDecimal("1.05")).roundTo(increment, RoundingMode.UP)

/** The price a trigger watches: the last trade where the market offers it. */
private fun TriggerOrderSupport.reference(): TriggerReferencePrice? =
    when (val policy = referencePrice) {
      is TriggerReferencePricePolicy.UserSelectable ->
          TriggerReferencePrice.LAST_TRADE.takeIf { it in policy.prices }
              ?: policy.prices.firstOrNull()
      is TriggerReferencePricePolicy.HostSelected -> null
    }
