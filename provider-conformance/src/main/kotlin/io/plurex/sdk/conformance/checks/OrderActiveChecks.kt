package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Duration.Companion.minutes

private const val TRADING_OFF =
    "The run is not allowed to let an order trade (config.allowOrdersToTrade is off)"

/** The account's position in a derivative market, as the sizes of its long and short sides. */
internal data class Sides(val long: BigDecimal, val short: BigDecimal) {
  val net: BigDecimal
    get() = long - short

  fun same(other: Sides) = long.compareTo(other.long) == 0 && short.compareTo(other.short) == 0
}

internal fun MarketPosition.sides() =
    Sides(longSide?.size ?: BigDecimal.ZERO, shortSide?.size ?: BigDecimal.ZERO)

internal suspend fun CheckContext.position(market: Market): MarketPosition? =
    (host.getMarketState(credential, market.instrument) as? MarketState.Derivative)?.position

/**
 * A check that lets orders trade. Its [rollback] reverses what it traded, whether or not the check
 * passed. It cancels an order that is still open, reads the amount traded from the host, and trades
 * that amount the other way.
 */
abstract class TradingCheck(name: String, protected val market: Market) : OrderPlacingCheck(name) {
  /** The orders that may have traded and have not been reversed, each with its position effect. */
  protected val toUnwind = mutableListOf<Pair<String, PositionEffect?>>()
  private var before: Sides? = null

  protected suspend fun CheckContext.requireTrading() {
    if (!config.allowOrdersToTrade) skip(SkipClass.TRADING_OFF, TRADING_OFF)
    rememberPosition()
  }

  /** Keeps the position as it is now, which is what the rollback returns to. */
  protected suspend fun CheckContext.rememberPosition() {
    before = position(market)?.sides()
  }

  /** Trades [order] back now, so that the check's next order needs no more funds than this one. */
  protected suspend fun CheckContext.tradeBack(order: Order) {
    unwind(order, effect = null)
    undo(order.id)
  }

  /** Sizes a market order for [size] contracts, in a way that the market supports for [side]. */
  protected fun sizing(
      spec: MarketOrderSpec,
      side: OrderSide,
      price: BigDecimal,
      size: BigDecimal,
      preferNotional: Boolean,
      exactly: Boolean,
  ): MarketSizing {
    val offered = if (side == OrderSide.BUY) spec.sizingSupport.buy else spec.sizingSupport.sell
    fun bySize(): MarketSizing {
      val rules = spec.size!!
      return MarketSizing.Size(
          if (exactly) size.roundTo(rules.increment, RoundingMode.DOWN)
          else size.max(rules.min ?: size).roundTo(rules.increment, RoundingMode.UP))
    }
    fun byNotional(): MarketSizing {
      val rules = spec.notional!!
      val worth =
          market.contractDetails.quoteValue(market.instrument, price, size)
              ?: skip(
                  SkipClass.CIRCUMSTANCE,
                  "The value of an order in ${market.instrument} cannot be calculated")
      // An order by notional buys at the price at that moment. A twentieth more is ordered, so that
      // the amount bought, and later sold back, stays above the minimum size.
      val amount =
          (if (exactly) worth else worth.multiply(BigDecimal("1.05"))).max(rules.min ?: worth)
      return MarketSizing.Notional(
          rules.increment?.let { amount.roundTo(it, RoundingMode.UP) }
              ?: amount.stripTrailingZeros())
    }
    return when {
      preferNotional && MarketOrderSizingType.NOTIONAL in offered -> byNotional()
      MarketOrderSizingType.SIZE in offered -> bySize()
      MarketOrderSizingType.NOTIONAL in offered -> byNotional()
      else ->
          skip(
              SkipClass.NOT_DECLARED,
              "${market.instrument} does not declare how to size a market order to $side")
    }
  }

  /**
   * An order that trades now. It is a market order if the market accepts them, with
   * [positionEffect] if one is given. Otherwise it is a limit order past the touch, which does not
   * rest.
   */
  protected suspend fun CheckContext.tradingOrder(
      side: OrderSide,
      size: BigDecimal?,
      positionEffect: PositionEffect? = null,
      reduceOnly: Boolean = false,
      asLimit: Boolean = false,
  ): NewOrder {
    val touch = touch(market, side)
    val spec = market.orderTypes.market.takeIf { !asLimit }
    val clientId =
        clientOrderId().takeIf { host.host.capabilities.submitOrder.supportsClientOrderId }
    val type =
        if (spec != null && (positionEffect == null || spec.options.supportsPositionEffect)) {
          val tif =
              MarketOrderTif.IOC.takeIf { it in spec.options.supportedTimeInForce }
                  ?: spec.options.supportedTimeInForce.first()
          val sized =
              sizing(
                  spec,
                  side,
                  touch,
                  size ?: market.smallestLimitSize(touch),
                  preferNotional = size == null && !market.instrument.isDerivative(),
                  exactly = size != null)
          NewOrder.Market(sized, tif)
        } else {
          val options = market.orderTypes.limit.options
          if (positionEffect != null && !options.supportsPositionEffect)
              skip(
                  SkipClass.NOT_DECLARED,
                  "${market.instrument} does not declare a position effect on an order that trades")
          val tif =
              listOf(LimitOrderTif.IOC, LimitOrderTif.FOK, LimitOrderTif.GTC).first {
                it in options.supportedTimeInForce
              }
          val price = market.crossingLimitPrice(touch, side)
          val increment = market.orderTypes.limit.size.increment
          // On spot, a fee can be taken from the asset that is bought. A twentieth more is ordered,
          // so that what is left to sell back stays above the minimum size.
          val least = market.smallestLimitSize(price)
          val smallest =
              if (market.instrument.isDerivative()) least
              else least.multiply(BigDecimal("1.05")).roundTo(increment, RoundingMode.UP)
          NewOrder.Limit(
              size?.roundTo(increment, RoundingMode.DOWN) ?: smallest, price, tif, postOnly = false)
        }
    return NewOrder(market.instrument, side, clientId, reduceOnly, positionEffect, type)
  }

  /**
   * Submits an order that should trade and waits for the host to show it closed. The order must
   * have traded, and must not be reported as rejected or as a liquidation. If [echoed] is true, it
   * must also be reported as it was submitted.
   */
  protected suspend fun CheckContext.trade(order: NewOrder, echoed: Boolean = false): Order {
    val accepted = submit(order)
    toUnwind += accepted.id to order.positionEffect
    ensure(accepted.state != OrderState.PENDING || accepted.sizeTraded.signum() == 0) {
      "A pending order is reported as having traded ${accepted.sizeTraded}"
    }
    if (echoed) ensureEchoes(order, accepted, "as accepted")
    val closed = awaitClosed(accepted.id)
    working -= accepted.id
    ensure(closed.state != OrderState.REJECTED) {
      "Order ${closed.id}, priced to trade, was rejected"
    }
    ensure(closed.sizeTraded.signum() > 0) {
      "Order ${closed.id}, priced to trade, closed as ${closed.state} with nothing traded"
    }
    ensure(closed.origin !is OrderOrigin.Liquidation) {
      "The account's own order ${closed.id} is reported as a liquidation"
    }
    ensure((closed.averagePrice?.signum() ?: 1) > 0) {
      "Order ${closed.id} traded at an average price of ${closed.averagePrice}"
    }
    if (echoed) ensureEchoes(order, closed, "as read once closed")
    ledger.record(closed.id, closed.instrument, OrderEvent.CREATED, OrderEvent.TRADED)
    return closed
  }

  /** Requires [order] to be among the market's closed orders, if the host lists them. */
  protected suspend fun CheckContext.ensureListedClosed(order: Order) {
    if (!host.host.capabilities.listClosedOrders.byInstrument.supported) return
    val query = ClosedOrdersQuery(OrdersScope.ByInstrument(market.instrument))
    val what = "The closed orders of ${market.instrument}"
    // In a listing that runs newest first, reading can stop at an order created well before this
    // one. If the history has not caught up with the fill yet, reading it again finds the order.
    // Reading further back does not.
    val newestFirst =
        host.host.capabilities.listClosedOrders.byInstrument.defaultOrdering ==
            CursorResultOrdering.REVERSE_CHRONOLOGICAL
    val passed = order.createdAt - 1.minutes
    val listed =
        await({ it != null }) {
          follow(
                  what,
                  { orders: List<Order> ->
                    orders.any { it.id == order.id } ||
                        (newestFirst && orders.any { it.createdAt < passed })
                  }) {
                    host.listClosedOrders(credential, query, it)
                  }
              .find { it.id == order.id }
        }
    ensure(listed?.state == order.state) {
      if (listed == null) "$what do not contain order ${order.id}, which is ${order.state}"
      else "$what list order ${order.id}, which is ${order.state}, with the state ${listed.state}"
    }
  }

  /**
   * Waits until [expected] is true of the account's position, and fails with [what] if it never is.
   */
  protected suspend fun CheckContext.awaitPosition(
      what: String,
      expected: (MarketPosition) -> Boolean,
  ): MarketPosition? {
    if (!market.instrument.isDerivative()) return null
    val position = await({ it != null && expected(it) }) { position(market) }
    ensure(position != null && expected(position)) {
      "$what: the position is reported as $position"
    }
    return position
  }

  /** Reverses what [order] traded: sells it back, buys it back, or closes its position. */
  private suspend fun CheckContext.unwind(order: Order, effect: PositionEffect?) {
    val instrument = market.instrument
    val back = order.side.opposite()
    var size = order.sizeTraded
    if (!instrument.isDerivative() && back == OrderSide.SELL) {
      // A fee taken from the asset that was bought leaves less than was traded, so sell only what
      // is left.
      val held =
          when (val state = host.getMarketState(credential, instrument)) {
            is MarketState.Spot -> state.base.available
            is MarketState.SpotMargin -> state.base.available
            is MarketState.Derivative -> size
          }
      size = size.min(held)
    }
    val sizes = market.orderTypes.market?.size ?: market.orderTypes.limit.size
    size = size.roundTo(sizes.increment, RoundingMode.DOWN)
    // An amount below the minimum size cannot be traded back, and is too small to matter.
    if (size.signum() <= 0 || size < (sizes.min ?: size)) return
    val reverse =
        tradingOrder(
            back,
            size,
            positionEffect = PositionEffect.CLOSE.takeIf { effect == PositionEffect.OPEN },
            reduceOnly = effect == null && reduces(back))
    val accepted = submit(reverse)
    val closed = awaitClosed(accepted.id)
    working -= accepted.id
    ledger.record(closed.id, instrument, OrderEvent.CREATED, OrderEvent.TRADED)
    check(!instrument.isDerivative() || closed.sizeTraded.compareTo(size) == 0) {
      "The order that trades back $size of order ${order.id} traded ${closed.sizeTraded}"
    }
  }

  /**
   * Whether the order to [back] that reverses a trade can be marked reduce only. The position
   * before the check must have been flat or on the other side, and the market must support reduce
   * only. Without that mark, an exchange can apply its minimum value to the order, and a price
   * change can have taken a small position below that minimum.
   */
  private fun reduces(back: OrderSide): Boolean {
    val net = before?.net ?: return false
    if (net.signum() == (if (back == OrderSide.SELL) -1 else 1)) return false
    return market.orderTypes.market?.options?.supportsReduceOnly
        ?: market.orderTypes.limit.options.supportsReduceOnly
  }

  override suspend fun rollback(context: CheckContext) {
    val failures = mutableListOf<String>()
    with(context) {
      // Go through the newest orders first.
      for ((orderId, effect) in toUnwind.toList().asReversed()) {
        try {
          if (effect == PositionEffect.CLOSE) continue
          val order = readOrder(orderId)
          if (order != null && !order.closed)
              runCatching { host.cancelOrder(credential, OrderIdentifier.ById(orderId)) }
          val closed = awaitClosed(orderId)
          working -= orderId
          if (closed.sizeTraded.signum() > 0 && !undone(orderId)) unwind(closed, effect)
        } catch (e: Exception) {
          failures += "order $orderId: ${e.message}"
        }
      }
      toUnwind.clear()
      runCatching { cancelLeft(working) }.exceptionOrNull()?.let { failures += "${it.message}" }
      val start = before
      if (start != null && failures.isEmpty()) {
        val after = await({ it != null && it.sides().same(start) }) { position(market) }
        if (after == null || !after.sides().same(start))
            failures += "the position was $start before the check and is ${after?.sides()} after it"
      }
    }
    if (failures.isNotEmpty()) error("Not everything that was traded was traded back: $failures")
  }

  /**
   * The orders whose positions the check closed itself, so the rollback has nothing to reverse for
   * them.
   */
  private val closedAgain = mutableSetOf<String>()

  protected fun undo(orderId: String) {
    closedAgain += orderId
  }

  private fun undone(orderId: String) = orderId in closedAgain
}

/**
 * A market order trades. It is reported as it was submitted, closes with a size traded, is among
 * the closed orders, and moves the account's position by the amount it traded. It is then traded
 * back.
 */
class MarketOrderTradesCheck(market: Market) :
    TradingCheck("A market order trades and is traded back in ${market.instrument}", market) {
  override suspend fun perform(context: CheckContext): String =
      with(context) {
        requireTrading()
        if (market.orderTypes.market == null)
            skip(SkipClass.NOT_DECLARED, "${market.instrument} does not declare market orders")
        val before = position(market)?.sides()
        val side = fundedSide(market, book(market).ask)
        val traded = trade(tradingOrder(side, size = null), echoed = true)
        ensure(traded.type is Order.Market) { "A market order is reported as ${traded.type}" }
        ensureListedClosed(traded)
        if (before != null) {
          val moved = if (side == OrderSide.BUY) traded.sizeTraded else traded.sizeTraded.negate()
          val position =
              awaitPosition("After a $side of ${traded.sizeTraded}, starting from $before") {
                (it.sides().net - before.net).compareTo(moved) == 0
              }
          position?.let { held -> wrong(held)?.let { fail(it) } }
          ledger.recordPositionIds(traded.id, position)
        }
        "$side ${traded.sizeTraded} at ${traded.averagePrice ?: "a price not reported"}, " +
            "order ${traded.id}"
      }
}

/**
 * A limit order priced past the top of the order book trades at once. It closes with a size traded,
 * at a price no worse than its limit, and is among the closed orders. It is then traded back.
 */
class LimitOrderFillsCheck(market: Market) :
    TradingCheck("A limit order priced to trade fills in ${market.instrument}", market) {
  override suspend fun perform(context: CheckContext): String =
      with(context) {
        requireTrading()
        val side = fundedSide(market, book(market).ask)
        val order = tradingOrder(side, size = null, asLimit = true)
        val limit = order.type as NewOrder.Limit
        val traded = trade(order)
        ensure(traded.type is Order.Limit) { "A limit order is reported as ${traded.type}" }
        traded.averagePrice?.let { average ->
          ensure(if (side == OrderSide.BUY) average <= limit.price else average >= limit.price) {
            "A $side limited to ${limit.price} traded at an average price of $average"
          }
        }
        ensure(traded.sizeTraded <= limit.size) {
          "An order of ${limit.size} traded ${traded.sizeTraded}"
        }
        ensureListedClosed(traded)
        "$side ${traded.sizeTraded} at ${traded.averagePrice ?: "a price not reported"}, " +
            "limited to ${limit.price}, order ${traded.id}"
      }
}

/**
 * With the account in hedge mode, an order that opens a long and one that opens a short leave a
 * position with both sides. Each side has the size that its order traded, and its own ID. Orders
 * that close each side then return the position to what it was.
 */
class HedgeModePositionCheck(market: Market) :
    TradingCheck("A hedged ${market.instrument} holds a long and a short at once", market) {
  private var original: PositionMode? = null

  override suspend fun perform(context: CheckContext): String =
      with(context) {
        requireTrading()
        if (!market.instrument.isDerivative())
            skip(SkipClass.NOT_DECLARED, "${market.instrument} has no positions")
        // Skip before changing the mode if no order that trades can have a position effect.
        val spec = market.orderTypes.market
        if (spec?.options?.supportsPositionEffect != true &&
            !market.orderTypes.limit.options.supportsPositionEffect)
            skip(
                SkipClass.NOT_DECLARED,
                "${market.instrument} does not declare a position effect on an order that trades")
        original = enterHedging(market)
        val before =
            position(market)?.sides()
                ?: fail("The account's state in ${market.instrument} contains no position")

        val long = trade(tradingOrder(OrderSide.BUY, null, PositionEffect.OPEN))
        val short = trade(tradingOrder(OrderSide.SELL, null, PositionEffect.OPEN))
        val both = Sides(before.long + long.sizeTraded, before.short + short.sizeTraded)
        val hedged =
            awaitPosition(
                "After opening a long of ${long.sizeTraded} and a short of " +
                    "${short.sizeTraded}, starting from $before") {
                  it.sides().same(both)
                }!!
        wrong(hedged)?.let { fail(it) }
        ensure(hedged.mode == null || hedged.mode == PositionMode.HEDGING) {
          "A position with both sides is reported as ${hedged.mode}"
        }
        ledger.recordPositionIds(long.id, hedged.copy(shortSide = null))
        ledger.recordPositionIds(short.id, hedged.copy(longSide = null))

        val closedLong = trade(tradingOrder(OrderSide.SELL, long.sizeTraded, PositionEffect.CLOSE))
        ensure(closedLong.sizeTraded.compareTo(long.sizeTraded) == 0) {
          "Closing a long of ${long.sizeTraded} traded ${closedLong.sizeTraded}"
        }
        undo(long.id)
        val closedShort = trade(tradingOrder(OrderSide.BUY, short.sizeTraded, PositionEffect.CLOSE))
        ensure(closedShort.sizeTraded.compareTo(short.sizeTraded) == 0) {
          "Closing a short of ${short.sizeTraded} traded ${closedShort.sizeTraded}"
        }
        undo(short.id)
        awaitPosition("After closing both sides, starting from $before") { it.sides().same(before) }
        "a long of ${long.sizeTraded} and a short of ${short.sizeTraded}, opened and closed"
      }

  override suspend fun rollback(context: CheckContext) {
    val failure = runCatching { super.rollback(context) }.exceptionOrNull()
    original?.let { context.host.setMarketPositionMode(context.credential, market.instrument, it) }
    failure?.let { throw it }
  }
}

/**
 * The fills of each order that the run traded in a market are in every listing of fills the host
 * declares. Each fill has its order's market and side, and the fills of an order add up to what it
 * traded.
 */
class FillsCheck(private val market: Market) :
    Check(
        "The fills of the orders that traded in ${market.instrument} are listed",
        CheckScope.ORDERS) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val listing = host.host.capabilities.listFills
    val instrument = market.instrument
    if (!context.config.allowOrdersToTrade) skip(SkipClass.TRADING_OFF, TRADING_OFF)
    if (!listing.byOrderId.supported &&
        !listing.global.supported &&
        !listing.byInstrument.supported)
        skip(SkipClass.NOT_DECLARED, "The host does not declare a listing of fills")
    val traded =
        context.ledger.orders
            .filter { it.instrument == instrument && OrderEvent.TRADED in it.events }
            .map { it.orderId }
            .distinct()
    if (traded.isEmpty()) skip(SkipClass.CIRCUMSTANCE, "No order of the run traded in $instrument")
    val orders = traded.map { context.awaitClosed(it) }
    val fired = FiredOrders(context, orders)

    fun List<Fill>.of(order: Order) = filter { it.orderId == order.id }
    val listings = buildList {
      if (listing.byOrderId.supported)
          for (order in orders) {
            val query = FillsQuery.ByOrderId(order.id)
            add("The fills of order ${order.id}" to query)
          }
      if (listing.byInstrument.supported)
          add("The fills of $instrument" to FillsQuery.ByInstrument(instrument))
      if (listing.global.supported) add("The fills of the account" to FillsQuery.Global)
    }
    for ((what, query) in listings) {
      val wanted =
          if (query is FillsQuery.ByOrderId) orders.filter { it.id == query.orderId } else orders
      fun List<Fill>.enough() =
          wanted.all { order -> of(order).sumOf { it.size }.compareTo(order.sizeTraded) >= 0 }
      val fills =
          context.await({ it.enough() }) {
            context.follow(
                what, { fills: List<Fill> -> query !is FillsQuery.ByOrderId && fills.enough() }) {
                  val page = host.listFills(context.credential, query, it)
                  if (query is FillsQuery.ByOrderId) page
                  else page.copy(items = page.items.map { fill -> fired.named(fill) })
                }
          }
      val ids = fills.mapNotNull { it.id }
      ensure(ids.toSet().size == ids.size) { "$what contain one fill twice" }
      if (query is FillsQuery.ByOrderId)
          ensure(fills.all { it.orderId == query.orderId }) {
            "$what contain a fill of another order"
          }
      if (query is FillsQuery.ByInstrument)
          ensure(fills.all { it.instrument == instrument }) {
            "$what contain a fill of another market"
          }
      for (order in wanted) {
        val own = fills.of(order)
        val sum = own.sumOf { it.size }
        ensure(sum.compareTo(order.sizeTraded) == 0) {
          "$what add up to $sum for order ${order.id}, which traded ${order.sizeTraded}"
        }
        for (fill in own) {
          ensure(fill.instrument == order.instrument && fill.side == order.side) {
            "A fill of order ${order.id}, a ${order.side} in ${order.instrument}, is " +
                "reported as $fill"
          }
          ensure(fill.price.signum() > 0 && fill.size.signum() > 0) {
            "A fill has no price or no size: $fill"
          }
        }
      }
    }
    return "${orders.size} orders, in ${listings.size} listings"
  }
}

/**
 * Matches fills to the trigger orders among [traded]. When a trigger order fires, an exchange can
 * create a second order with its own ID. The host finds the order by either ID, but a listing of a
 * market's fills can name the second one. That order is recognised by its client order ID.
 */
private class FiredOrders(private val context: CheckContext, private val traded: List<Order>) {
  private val fired =
      traded
          .filter { it.type is Order.TriggerLimit || it.type is Order.TriggerMarket }
          .filter { it.clientOrderId != null }
  private val since = traded.minOf { it.createdAt }
  private val names = traded.associate { it.id to it.id }.toMutableMap()

  /**
   * Returns [fill] with the ID of the order as it was placed, if it names the order created on
   * firing.
   */
  suspend fun named(fill: Fill): Fill {
    if (fired.isEmpty() || fill.executedAt < since) return fill
    val name =
        names.getOrPut(fill.orderId) {
          val became = context.readOrder(fill.orderId)
          fired
              .find {
                it.clientOrderId == became?.clientOrderId &&
                    it.instrument == became?.instrument &&
                    it.side == became.side
              }
              ?.id ?: fill.orderId
        }
    return fill.copy(orderId = name)
  }
}
