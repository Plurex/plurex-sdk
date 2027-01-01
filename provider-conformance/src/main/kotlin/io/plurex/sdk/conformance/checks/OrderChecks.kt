package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import java.math.BigDecimal
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

/** A resting order, as it was submitted and as the host accepted it. */
class Rested(val submitted: NewOrder, val order: Order) {
  val id: String
    get() = order.id

  val clientOrderId: String?
    get() = submitted.clientOrderId
}

/**
 * A check that places orders. Its [rollback] cancels every order it placed, unless the check saw
 * the order closed. A check that fails halfway therefore leaves no order open.
 */
abstract class OrderPlacingCheck(name: String, scope: CheckScope = CheckScope.ORDERS) :
    Check(name, scope) {
  /** The orders placed that may still be open. */
  protected val working = mutableListOf<String>()

  protected suspend fun CheckContext.submit(order: NewOrder): Order =
      host.submitOrder(credential, order).also { working += it.id }

  /**
   * Places the smallest limit order that [market] accepts, priced a fifth away from the top of book
   * so that it rests. Checks that the host accepted it with the right market and side.
   */
  protected suspend fun CheckContext.rest(
      market: Market,
      side: OrderSide? = null,
      positionEffect: PositionEffect? = null,
      postOnly: Boolean = false,
  ): Rested {
    val instrument = market.instrument
    if (LimitOrderTif.GTC !in market.orderTypes.limit.options.supportedTimeInForce)
        skip(
            SkipClass.NOT_DECLARED,
            "$instrument does not declare limit orders that rest until cancelled (GTC)")
    val onSide = side ?: fundedSide(market)
    val price = restingLimitPrice(market, onSide)
    val submitted =
        NewOrder(
            instrument = instrument,
            side = onSide,
            clientOrderId =
                clientOrderId().takeIf { host.host.capabilities.submitOrder.supportsClientOrderId },
            reduceOnly = false,
            positionEffect = positionEffect,
            type =
                NewOrder.Limit(market.smallestLimitSize(price), price, LimitOrderTif.GTC, postOnly),
        )
    val accepted = submit(submitted)
    ensure(!accepted.closed) {
      "An order priced to rest was accepted in the state ${accepted.state}"
    }
    ensure(accepted.state != OrderState.PENDING || accepted.sizeTraded.signum() == 0) {
      "A pending order is reported as having traded ${accepted.sizeTraded}"
    }
    ensure(accepted.instrument == instrument && accepted.side == onSide) {
      "Submitted to $onSide in $instrument, but the host reported it as " +
          "${accepted.side} in ${accepted.instrument}"
    }
    return Rested(submitted, accepted)
  }

  /**
   * Cancels a resting order, waits for the host to show it as cancelled, and adds it to the ledger.
   */
  protected suspend fun CheckContext.cancelRested(rested: Rested): Order {
    host.cancelOrder(credential, OrderIdentifier.ById(rested.id))
    return cancelled(rested)
  }

  /** Waits for the host to show a resting order as cancelled, and adds it to the ledger. */
  protected suspend fun CheckContext.cancelled(rested: Rested): Order {
    val cancelled = awaitCancelled(rested.id)
    working -= rested.id
    ledger.record(rested.id, rested.order.instrument, OrderEvent.CREATED, OrderEvent.CANCELLED)
    return cancelled
  }

  override suspend fun rollback(context: CheckContext) = context.cancelLeft(working)
}

/** The scopes that the host can list open orders in and that include the orders of [instrument]. */
internal fun Host.openOrderScopes(instrument: Instrument): List<OrdersScope> =
    listOfNotNull(
        OrdersScope.ByInstrument(instrument).takeIf {
          capabilities.listOpenOrders.byInstrument.supported
        },
        OrdersScope.Global.takeIf { capabilities.listOpenOrders.global.supported },
    )

internal suspend fun CheckContext.openOrders(scope: OrdersScope): List<Order> =
    host.listEvery { host.listOpenOrders(credential, scope, it) }

/**
 * Requires [order] to be in every listing of open orders the host has, or in none if not [listed].
 */
internal suspend fun CheckContext.ensureListedOpen(order: Order, listed: Boolean) {
  for (scope in host.host.openOrderScopes(order.instrument)) {
    val open =
        await({ orders: List<Order> -> orders.any { it.id == order.id } == listed }) {
          openOrders(scope)
        }
    ensure(open.any { it.id == order.id } == listed) {
      if (listed) "Order ${order.id} is open but is not among the open orders of $scope"
      else "Order ${order.id} is closed but is still among the open orders of $scope"
    }
    ensure(open.none { it.closed }) { "The open orders of $scope contain a closed order" }
    if (scope is OrdersScope.ByInstrument)
        ensure(open.all { it.instrument == scope.instrument }) {
          "The open orders of $scope contain an order of another market"
        }
  }
}

/**
 * Checks the time of an order's last change, if the host reports one. It must not be earlier than
 * the order's creation, or than the last change in [before], which is the same order as the host
 * reported it earlier.
 */
internal fun ensureLastChange(order: Order, where: String, before: Order? = null) {
  val updatedAt = order.updatedAt ?: return
  ensure(updatedAt >= order.createdAt) {
    "Order ${order.id}, $where: its last change, at $updatedAt, is before it was " +
        "created, at ${order.createdAt}"
  }
  val earlier = before?.updatedAt ?: return
  ensure(updatedAt >= earlier) {
    "Order ${order.id}, $where: its last change is reported at $updatedAt, which is " +
        "before $earlier, the time reported for its last change at an earlier stage"
  }
}

/**
 * A limit order priced to rest is accepted as it was submitted and found by every read the host
 * declares. It is then cancelled and found closed. If the host reports when the order last changed,
 * that time is never before the order was created and never goes back from one read to the next.
 *
 * Some markets never list an order that closed with nothing traded. [ClosedOrdersListingCheck]
 * covers their closed orders.
 */
class RestingLimitOrderCheck(private val market: Market) :
    OrderPlacingCheck("A limit order rests and is cancelled in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val credential = context.credential
    val capabilities = host.host.capabilities
    val instrument = market.instrument
    val rested = with(context) { rest(market) }
    val byId = OrderIdentifier.ById(rested.id)

    ensureEchoes(rested.submitted, rested.order, "as accepted")
    ensureLastChange(rested.order, "as accepted")
    val resting = context.awaitResting(rested.id)
    ensureEchoes(rested.submitted, resting, "as read")
    ensureLastChange(resting, "as read", before = rested.order)
    val clientId = rested.clientOrderId
    if (clientId != null && capabilities.getOrder.supportsByClientOrderId) {
      val found = host.getOrder(credential, OrderIdentifier.ByClientOrderId(clientId))
      ensure(found.id == rested.id) {
        "When asked for the order by client order ID, the host returned ${found.id}"
      }
    }
    if (clientId != null && capabilities.getOrder.supportsByClientOrderIdForInstrument) {
      val found =
          host.getOrder(
              credential, OrderIdentifier.ByClientOrderIdForInstrument(instrument, clientId))
      ensure(found.id == rested.id) {
        "When asked for the order by client order ID in $instrument, the host returned ${found.id}"
      }
    }
    context.ensureListedOpen(resting, listed = true)

    host.cancelOrder(credential, byId)
    val cancelled = context.awaitCancelled(rested.id)
    ensureEchoes(rested.submitted, cancelled, "as read once cancelled")
    ensureLastChange(cancelled, "as read once cancelled", before = resting)
    context.ensureListedOpen(cancelled, listed = false)
    if (capabilities.listClosedOrders.byInstrument.supported && !market.neverListsUntraded) {
      val query = ClosedOrdersQuery(OrdersScope.ByInstrument(instrument))
      val closed =
          context.await({ it != null }) {
            context
                .follow(
                    "The closed orders of $instrument",
                    { orders: List<Order> -> orders.any { it.id == rested.id } }) {
                      host.listClosedOrders(credential, query, it)
                    }
                .find { it.id == rested.id }
          }
      ensure(closed?.state == OrderState.CANCELLED) {
        if (closed == null) "The cancelled order is not among the closed orders of $instrument"
        else
            "The cancelled order is listed among the closed orders of $instrument with the " +
                "state ${closed.state}"
      }
    }
    expectError(ErrorCodes.ORDER_ALREADY_CLOSED, "Cancelling a cancelled order") {
      host.cancelOrder(credential, byId)
    }
    context.ledger.record(rested.id, instrument, OrderEvent.CREATED, OrderEvent.CANCELLED)
    val type = rested.submitted.type as NewOrder.Limit
    return "${rested.submitted.side} ${type.size} at ${type.price}, order ${rested.id}"
  }
}

private val Market.neverListsUntraded: Boolean
  get() = untradedClosedOrdersListed == UntradedClosedOrdersListed.Never

/**
 * A cancelled order is in every listing of closed orders the host declares: across all markets, in
 * its own market, and in each listing bounded by a time. The bounds are a minute before and a
 * minute after the order was created. A listing of the orders after a time is followed to its end.
 *
 * If the market declares that it never lists an order that closed with nothing traded, the order
 * must be in none of the listings. They are read until the run's patience runs out, because a
 * history can show a cancel a moment late.
 */
class ClosedOrdersListingCheck(private val market: Market) :
    OrderPlacingCheck(
        if (market.neverListsUntraded)
            "A cancelled order is not among the closed orders of ${market.instrument}"
        else "A cancelled order is among the closed orders of ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    val listing = context.host.host.capabilities.listClosedOrders
    val global = OrdersScope.Global
    val own = OrdersScope.ByInstrument(market.instrument)
    val declared =
        listOf(
                Triple(listing.global, global, 0),
                Triple(listing.byInstrument, own, 0),
                Triple(listing.globalBefore, global, -1),
                Triple(listing.byInstrumentBefore, own, -1),
                Triple(listing.globalAfter, global, 1),
                Triple(listing.byInstrumentAfter, own, 1))
            .filter { (capability, _, _) -> capability.supported }
    if (declared.isEmpty())
        skip(SkipClass.NOT_DECLARED, "The host does not declare a listing of closed orders")

    val rested = with(context) { rest(market) }
    context.awaitResting(rested.id)
    val cancelled = with(context) { cancelRested(rested) }
    val listings =
        declared.map { (capability, scope, bounded) ->
          val bound =
              when (bounded) {
                -1 -> TimeBound.Before(cancelled.createdAt + 1.minutes)
                1 -> TimeBound.After(cancelled.createdAt - 1.minutes)
                else -> null
              }
          Listing(
              ClosedOrdersQuery(scope, bound),
              newestFirst =
                  capability.defaultOrdering == CursorResultOrdering.REVERSE_CHRONOLOGICAL)
        }
    if (market.neverListsUntraded) {
      context.ensureNeverListed(cancelled, listings)
      return "order ${rested.id} is in none of ${listings.size} listings"
    }
    for (each in listings) {
      val listed =
          context.await({ orders: List<Order> -> orders.any { it.id == rested.id } }) {
            context.read(each, cancelled)
          }
      val found =
          listed.find { it.id == rested.id }
              ?: fail(
                  "${each.what} do not contain order ${rested.id}, created ${cancelled.createdAt}")
      ensure(found.state == OrderState.CANCELLED) {
        "${each.what} list the order with the state ${found.state}"
      }
      ensureClosedInScope(each, listed)
    }
    return "order ${rested.id} is in ${listings.size} listings"
  }

  private class Listing(val query: ClosedOrdersQuery, val newestFirst: Boolean) {
    val what = "The closed orders of ${query.scope}${query.bound?.let { ", $it" }.orEmpty()}"
  }

  /**
   * Reads every listing several times within the run's patience, and requires the order to be in
   * none.
   */
  private suspend fun CheckContext.ensureNeverListed(order: Order, listings: List<Listing>) {
    val started = TimeSource.Monotonic.markNow()
    while (true) {
      val last = started.elapsedNow() > config.patience
      for (each in listings) {
        val listed = read(each, order)
        ensure(listed.none { it.id == order.id }) {
          "${market.instrument} says it never lists an order that closed with nothing traded, " +
              "but order ${order.id} was cancelled and is there. Read: ${each.what}"
        }
        ensureClosedInScope(each, listed)
      }
      if (last) return
      delay(config.patience / 4)
    }
  }

  /**
   * Reads [listing] until [order] is found. In a listing that runs newest first, reading also stops
   * at an order created well before this one. Reading further would go through the account's whole
   * history every time. If the history has not caught up with the cancel yet, only reading it again
   * finds the order.
   */
  private suspend fun CheckContext.read(listing: Listing, order: Order): List<Order> {
    val toItsEnd = listing.query.bound is TimeBound.After
    val passed = order.createdAt - 1.minutes
    return follow(
        listing.what,
        { orders: List<Order> ->
          !toItsEnd &&
              (orders.any { it.id == order.id } ||
                  (listing.newestFirst && orders.any { it.createdAt < passed }))
        }) {
          host.listClosedOrders(credential, listing.query, it)
        }
  }

  private fun ensureClosedInScope(listing: Listing, listed: List<Order>) {
    ensure(listed.all { it.closed }) { "${listing.what} contain an order that is not closed" }
    if (listing.query.scope is OrdersScope.ByInstrument)
        ensure(listed.all { it.instrument == market.instrument }) {
          "${listing.what} contain an order of another market"
        }
  }
}

/**
 * Several orders can be read in one call, by each kind of identifier the host declares, while they
 * are open and after they are cancelled. An order that the host does not know is left out of the
 * answer.
 */
class GetOrdersCheck(private val market: Market) :
    OrderPlacingCheck("Several orders are read at once in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val capability = host.host.capabilities.getOrders
    val instrument = market.instrument
    if (!capability.supportsByIds &&
        !capability.supportsByClientOrderIds &&
        !capability.supportsByClientOrderIdsForInstrument)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare reading several orders at once (getOrders)")

    val rested = with(context) { listOf(rest(market), rest(market)) }
    rested.forEach { context.awaitResting(it.id) }
    val ids = rested.map { it.id }
    val clientIds = rested.mapNotNull { it.clientOrderId }
    val ways = buildList {
      if (capability.supportsByIds)
          add(
              "by IDs" to
                  OrderIdentifiers.ByIds(ids + listOfNotNull(context.config.missingOrderId)))
      if (clientIds.size == ids.size) {
        if (capability.supportsByClientOrderIds)
            add("by client order IDs" to OrderIdentifiers.ByClientOrderIds(clientIds))
        if (capability.supportsByClientOrderIdsForInstrument)
            add(
                "by client order IDs in $instrument" to
                    OrderIdentifiers.ByClientOrderIdsForInstrument(instrument, clientIds))
      }
    }
    if (ways.isEmpty())
        skip(
            SkipClass.NOTHING_TO_CHECK,
            "The host declares reading several orders by client order ID, but no " +
                "client order ID on an order")

    suspend fun read(state: OrderState) {
      for ((way, identifiers) in ways) {
        val read =
            context.await({ orders: List<Order> ->
              orders.map { it.id }.sorted() == ids.sorted() && orders.all { it.state == state }
            }) {
              host.getOrders(context.credential, identifiers)
            }
        ensure(read.map { it.id }.sorted() == ids.sorted()) {
          "The host was asked $way for $ids and answered with ${read.map { it.id }}"
        }
        ensure(read.all { it.state == state }) {
          "When read $way, the orders are in the states ${read.map { it.state }}, not $state"
        }
      }
    }
    read(OrderState.LIVE)
    with(context) { rested.forEach { cancelRested(it) } }
    read(OrderState.CANCELLED)
    return "$ids, ${ways.joinToString { it.first }}"
  }
}

/**
 * A trigger limit order whose trigger price is away from the market is accepted as it was
 * submitted. It is found live and among the open orders, and is then cancelled. Its limit price is
 * on the side that does not trade, so the order rests if its trigger fires.
 */
class TriggerLimitOrderCheck(private val market: Market) :
    OrderPlacingCheck("A trigger limit order rests and is cancelled in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val instrument = market.instrument
    val spec =
        market.orderTypes.triggerLimit
            ?: skip(SkipClass.NOT_DECLARED, "$instrument does not declare trigger limit orders")
    if (LimitOrderTif.GTC !in spec.options.supportedTimeInForce)
        skip(
            SkipClass.NOT_DECLARED,
            "$instrument does not declare trigger limit orders that rest until cancelled (GTC)")
    val side = context.fundedSide(market)
    val order = context.restingTriggerLimit(market, spec, side)
    val submitted =
        NewOrder(
            instrument = instrument,
            side = side,
            clientOrderId =
                clientOrderId().takeIf { host.host.capabilities.submitOrder.supportsClientOrderId },
            reduceOnly = false,
            type = order,
        )
    val accepted = with(context) { submit(submitted) }
    ensure(!accepted.closed) {
      "A trigger order set away from the market price was accepted in the state ${accepted.state}"
    }
    ensureEchoes(submitted, accepted, "as accepted")

    val waiting = context.awaitResting(accepted.id)
    ensureEchoes(submitted, waiting, "as read")
    val clientId = submitted.clientOrderId
    if (clientId != null && host.host.capabilities.getOrder.supportsByClientOrderId) {
      val found = host.getOrder(context.credential, OrderIdentifier.ByClientOrderId(clientId))
      ensure(found.id == accepted.id) {
        "When asked for the order by client order ID, the host returned ${found.id}"
      }
    }
    context.ensureListedOpen(waiting, listed = true)

    with(context) { cancelRested(Rested(submitted, accepted)) }
    return "$side when the price is ${order.trigger.condition} ${order.trigger.price}, " +
        "order ${accepted.id}"
  }
}

/**
 * The smallest trigger limit order to [side] that [market] accepts. Its trigger price is away from
 * the market, and its limit price is on the side that does not trade.
 */
internal suspend fun CheckContext.restingTriggerLimit(
    market: Market,
    spec: TriggerLimitOrderSpec,
    side: OrderSide,
): NewOrder.TriggerLimit {
  val instrument = market.instrument
  val conditions =
      if (side == OrderSide.BUY) spec.trigger.buyConditions else spec.trigger.sellConditions
  val condition =
      conditions.firstOrNull()
          ?: skip(
              SkipClass.NOT_DECLARED,
              "$instrument declares no trigger condition for an order to $side")
  val book = book(market)
  val current =
      (if (side == OrderSide.BUY) book.ask ?: book.bid else book.bid ?: book.ask)
          ?: skip(SkipClass.CIRCUMSTANCE, "The top of the order book for $instrument has no price")
  val rising = condition == TriggerCondition.REF_PRICE_GTE
  val triggerPrice =
      current
          .multiply(BigDecimal(if (rising) "1.03" else "0.97"))
          .roundTo(spec.trigger.price.increment, java.math.RoundingMode.HALF_UP)
  val price =
      current
          .multiply(BigDecimal(if (side == OrderSide.BUY) "0.96" else "1.04"))
          .roundTo(spec.price.increment, java.math.RoundingMode.HALF_UP)
  val reference =
      when (val policy = spec.trigger.referencePrice) {
        is TriggerReferencePricePolicy.UserSelectable -> policy.prices.firstOrNull()
        is TriggerReferencePricePolicy.HostSelected -> null
      }
  return NewOrder.TriggerLimit(
      size = market.smallestSize(spec.size, spec.value, price),
      price = price,
      timeInForce = LimitOrderTif.GTC,
      postOnly = false,
      trigger = Trigger(triggerPrice, condition, reference))
}

/**
 * Sets the account's position mode in [market] to hedging for a check. Returns the mode it had, for
 * the check to restore, or null if it was already hedging. Skips the check if the market has no
 * hedging, or if the mode has to be changed but cannot be both read and set.
 */
internal suspend fun CheckContext.enterHedging(market: Market): PositionMode? {
  val instrument = market.instrument
  val modes = market.settingSpecs.positionMode
  if (modes == null || PositionMode.HEDGING !in modes.supportedModes)
      skip(SkipClass.NOT_DECLARED, "$instrument does not declare the position mode HEDGING")
  if (!host.host.readsPositionMode(market))
      skip(
          SkipClass.CIRCUMSTANCE,
          "The position mode of $instrument cannot be read, so the check cannot change " +
              "it and then restore it")
  val mode = host.getMarketPositionMode(credential, instrument)
  if (mode == PositionMode.HEDGING) return null
  if (!host.host.setsPositionMode(market))
      skip(
          SkipClass.CIRCUMSTANCE,
          "The position mode of $instrument is $mode, and $instrument does not declare " +
              "a way to set it")
  host.setMarketPositionMode(credential, instrument, PositionMode.HEDGING)
  return mode
}

/**
 * With the account in hedge mode, a limit order that opens a long and one that opens a short both
 * rest. They are reported with the position effect they were submitted with, and are then
 * cancelled.
 */
class HedgeModeLimitOrderCheck(private val market: Market) :
    OrderPlacingCheck(
        "A limit order to open a long and one to open a short both rest in a hedged " +
            "${market.instrument}") {
  private var original: PositionMode? = null

  override suspend fun perform(context: CheckContext): String {
    val instrument = market.instrument
    if (!market.orderTypes.limit.options.supportsPositionEffect)
        skip(
            SkipClass.NOT_DECLARED,
            "$instrument does not declare a position effect on limit orders")
    original = context.enterHedging(market)
    for (side in OrderSide.entries) {
      val rested = with(context) { rest(market, side, PositionEffect.OPEN) }
      val resting = context.awaitResting(rested.id)
      for (order in listOf(rested.order, resting)) {
        ensure(order.positionEffect == null || order.positionEffect == PositionEffect.OPEN) {
          "An order to open a position is reported with the effect ${order.positionEffect}"
        }
      }
      with(context) { cancelRested(rested) }
    }
    return "a buy and a sell, each to open"
  }

  override suspend fun rollback(context: CheckContext) {
    super.rollback(context)
    original?.let { context.host.setMarketPositionMode(context.credential, market.instrument, it) }
  }
}

/**
 * Several resting orders are cancelled in one call. The host returns a result for each identifier,
 * exactly as it was given. The result is accepted for each order, and not found for an order ID
 * that the host does not know.
 */
class CancelOrdersCheck(private val market: Market, private val by: By) :
    OrderPlacingCheck("Several orders are cancelled ${by.words} in ${market.instrument}") {
  override val id: String
    get() = "cancel-orders-by-${by.name.lowercase().replace('_', '-')}"

  enum class By(val words: String) {
    IDS("by ID"),
    CLIENT_ORDER_IDS("by client order ID"),
    CLIENT_ORDER_IDS_FOR_INSTRUMENT("by client order ID in one market"),
  }

  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val capabilities = host.host.capabilities
    val declared =
        when (by) {
          By.IDS -> capabilities.cancelOrders.supportsByIds
          By.CLIENT_ORDER_IDS -> capabilities.cancelOrders.supportsByClientOrderIds
          By.CLIENT_ORDER_IDS_FOR_INSTRUMENT ->
              capabilities.cancelOrders.supportsByClientOrderIdsForInstrument
        }
    if (!declared)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare cancelling several orders ${by.words}")
    if (by != By.IDS && !capabilities.submitOrder.supportsClientOrderId)
        skip(SkipClass.NOT_DECLARED, "The host does not declare a client order ID on an order")

    val rested = with(context) { listOf(rest(market), rest(market)) }
    rested.forEach { context.awaitResting(it.id) }
    val missing = context.config.missingOrderId.takeIf { by == By.IDS }
    val own = rested.map { if (by == By.IDS) it.id else it.clientOrderId!! }
    val identifiers =
        when (by) {
          By.IDS -> OrderIdentifiers.ByIds(own + listOfNotNull(missing))
          By.CLIENT_ORDER_IDS -> OrderIdentifiers.ByClientOrderIds(own)
          By.CLIENT_ORDER_IDS_FOR_INSTRUMENT ->
              OrderIdentifiers.ByClientOrderIdsForInstrument(market.instrument, own)
        }
    val results = host.cancelOrders(context.credential, identifiers)
    ensure(results.map { it.identifier }.sorted() == (own + listOfNotNull(missing)).sorted()) {
      "The host was asked to cancel ${own + listOfNotNull(missing)} and answered for " +
          "${results.map { it.identifier }}"
    }
    for (result in results) {
      if (result.identifier == missing) {
        val failed =
            result as? CancelResult.Failed
                ?: fail(
                    "The cancellation of $missing, an order the host does not know, was " +
                        "accepted")
        ensure(failed.error.code == ErrorCodes.ORDER_NOT_FOUND) {
          "The cancellation of $missing failed with ${failed.error.code}, where " +
              "ORDER_NOT_FOUND was expected"
        }
      } else if (result is CancelResult.Failed) {
        fail("The cancellation of ${result.identifier} failed with ${result.error.code}")
      }
    }
    with(context) { rested.forEach { cancelled(it) } }
    return "${own.size} orders cancelled${missing?.let { ", $it not found" }.orEmpty()}"
  }
}

/** One call cancels every open order in one market. An order in another market stays open. */
class CancelAllOrdersInMarketCheck(private val market: Market) :
    OrderPlacingCheck("Every open order in ${market.instrument} is cancelled at once") {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    if (!host.host.capabilities.cancelAllOrders.supportsByInstrument)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare cancelling every order in one market")
    if (!context.config.exclusiveAccount)
        skip(
            SkipClass.SHARED_ACCOUNT,
            "The run does not have the account to itself (config.exclusiveAccount is off)")
    val rested = with(context) { listOf(rest(market), rest(market)) }
    val elsewhere =
        context.markets
            .firstOrNull { it.instrument != market.instrument }
            ?.let { with(context) { rest(it) } }
    (rested + listOfNotNull(elsewhere)).forEach { context.awaitResting(it.id) }

    host.cancelAllOrders(context.credential, OrdersScope.ByInstrument(market.instrument))
    with(context) { rested.forEach { cancelled(it) } }
    if (elsewhere != null) {
      val other = context.awaitSettled(elsewhere.id)
      ensure(other.state == OrderState.LIVE) {
        "Cancelling every order in ${market.instrument} left an order in " +
            "${elsewhere.order.instrument} in the state ${other.state}"
      }
      with(context) { cancelRested(elsewhere) }
    }
    return "${rested.size} orders cancelled" +
        elsewhere?.let { ", one in ${it.order.instrument} was left working" }.orEmpty()
  }
}

/**
 * One call cancels every open order of the account. The check places one in each of its markets.
 */
class CancelAllOrdersCheck : OrderPlacingCheck("Every open order is cancelled at once") {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    if (!host.host.capabilities.cancelAllOrders.supportsGlobal)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare cancelling every order of the account")
    if (!context.config.exclusiveAccount)
        skip(
            SkipClass.SHARED_ACCOUNT,
            "The run does not have the account to itself (config.exclusiveAccount is off)")
    if (context.markets.isEmpty())
        skip(SkipClass.NOTHING_TO_CHECK, "The run has no market to check")
    val rested = with(context) { markets.map { rest(it) } }
    rested.forEach { context.awaitResting(it.id) }

    host.cancelAllOrders(context.credential, OrdersScope.Global)
    with(context) { rested.forEach { cancelled(it) } }
    return "${rested.size} orders cancelled, in the markets " +
        "${rested.map { it.order.instrument.name() }}"
  }
}

/** A resting order is cancelled by its client order ID, in each way that the host declares. */
class CancelByClientOrderIdCheck(private val market: Market) :
    OrderPlacingCheck("An order is cancelled by its client order ID in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val capabilities = host.host.capabilities
    val instrument = market.instrument
    val ways =
        listOfNotNull<Pair<String, (String) -> OrderIdentifier>>(
            ("by client order ID" to { id: String -> OrderIdentifier.ByClientOrderId(id) }).takeIf {
              capabilities.cancelOrder.supportsByClientOrderId
            },
            ("by client order ID in $instrument" to
                    { id: String ->
                      OrderIdentifier.ByClientOrderIdForInstrument(instrument, id)
                    })
                .takeIf { capabilities.cancelOrder.supportsByClientOrderIdForInstrument })
    if (ways.isEmpty())
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare cancelling an order by its client order ID")
    if (!capabilities.submitOrder.supportsClientOrderId)
        skip(SkipClass.NOT_DECLARED, "The host does not declare a client order ID on an order")
    for ((_, identifier) in ways) {
      val rested = with(context) { rest(market) }
      context.awaitResting(rested.id)
      host.cancelOrder(context.credential, identifier(rested.clientOrderId!!))
      with(context) { cancelled(rested) }
    }
    return "cancelled ${ways.joinToString { it.first }}"
  }
}

/** An order that the host has never had is reported as not found, not as closed. */
class MissingOrderCheck : Check("An order that does not exist is not found", CheckScope.ORDERS) {
  override suspend fun perform(context: CheckContext): String {
    val missing =
        context.config.missingOrderId
            ?: skip(
                SkipClass.NOT_GIVEN,
                "This check needs the ID of an order that does not exist, and the run " +
                    "was not given one (config.missingOrderId)")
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
