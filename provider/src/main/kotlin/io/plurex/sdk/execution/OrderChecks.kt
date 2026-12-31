package io.plurex.sdk.execution

import java.math.BigDecimal
import kotlin.coroutines.cancellation.CancellationException

/*
 * Checks for a host that calls an exchange itself. The host makes them before it calls the
 * exchange. They check that the host declares the call, or the variant of it, and that an order to
 * submit keeps the rules of its market. When a check fails, nothing has been sent to the exchange.
 */

/**
 * Checks [order] against the rules of this market, which must be the market the order is for.
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the market does not accept the order's type. Throws
 * with [ErrorCodes.VALIDATION_FAILED] when the order breaks a rule. The error has one
 * [ExecutionError.Issue] for each fault, whose path names the field in the contract.
 */
fun Market.requireAccepts(order: NewOrder) {
  val issues = issuesWith(order)
  if (issues.isNotEmpty())
      throw ExecutionHostException(
          ExecutionError(
              code = ErrorCodes.VALIDATION_FAILED,
              message =
                  "The order breaks the rules of ${instrument.name()}: ${issues.first().message}",
              issues = issues,
          ))
}

/**
 * Returns every rule of this market that [order] breaks. The list is empty when the order keeps
 * them all. Throws with [ErrorCodes.NOT_SUPPORTED] when the market does not accept the order's
 * type.
 */
fun Market.issuesWith(order: NewOrder): List<ExecutionError.Issue> {
  val faults = Faults()
  when (val type = order.type) {
    is NewOrder.Limit -> {
      val spec = orderTypes.limit
      val at = "order.limit"
      faults.positionEffect(order, spec.options.supportsPositionEffect)
      faults.limit(this, order, at, type.size, type.price, spec.price, spec.size, spec.value)
      faults.limitOptions(order, at, type.timeInForce, type.postOnly, spec.options)
    }
    is NewOrder.TriggerLimit -> {
      val spec =
          orderTypes.triggerLimit ?: notSupported("trigger limit orders in ${instrument.name()}")
      val at = "order.trigger_limit"
      faults.positionEffect(order, spec.options.supportsPositionEffect)
      faults.limit(this, order, at, type.size, type.price, spec.price, spec.size, spec.value)
      faults.limitOptions(order, at, type.timeInForce, type.postOnly, spec.options)
      faults.trigger(order, at, type.trigger, spec.trigger)
    }
    is NewOrder.Market -> {
      val spec = orderTypes.market ?: notSupported("market orders in ${instrument.name()}")
      val at = "order.market"
      faults.positionEffect(order, spec.options.supportsPositionEffect)
      faults.sizing(order, at, type.sizing, spec.sizingSupport, spec.size, spec.notional)
      faults.marketOptions(order, at, type.timeInForce, spec.options)
    }
    is NewOrder.TriggerMarket -> {
      val spec =
          orderTypes.triggerMarket ?: notSupported("trigger market orders in ${instrument.name()}")
      val at = "order.trigger_market"
      faults.positionEffect(order, spec.options.supportsPositionEffect)
      faults.sizing(order, at, type.sizing, spec.sizingSupport, spec.size, spec.notional)
      faults.marketOptions(order, at, type.timeInForce, spec.options)
      faults.trigger(order, at, type.trigger, spec.trigger)
    }
  }
  return faults.found
}

private class Faults {
  val found = mutableListOf<ExecutionError.Issue>()

  fun add(path: String?, message: String) {
    found += ExecutionError.Issue(path, message)
  }

  fun positionEffect(order: NewOrder, supported: Boolean) {
    if (order.positionEffect != null && !supported)
        add("order.position_effect", "A position effect is not supported in this market")
    if (order.positionEffect == PositionEffect.OPEN && order.reduceOnly)
        add("order.position_effect", "An order that opens a position cannot be reduce only")
  }

  fun limit(
      market: Market,
      order: NewOrder,
      at: String,
      size: BigDecimal,
      price: BigDecimal,
      priceRules: PriceConstraints,
      sizeRules: SizeConstraints,
      valueRules: ValueConstraints,
  ) {
    increment("$at.price", "The price", price, priceRules.increment)
    size("$at.size", size, sizeRules)
    val least = valueRules.min
    val value = market.contractDetails.quoteValue(order.instrument, price, size)
    if (least != null && value != null && value < least)
        add(null, "The order's value must be at least $least ${order.instrument.quote}")
  }

  fun limitOptions(
      order: NewOrder,
      at: String,
      timeInForce: LimitOrderTif,
      postOnly: Boolean,
      options: LimitOrderOptionSupport,
  ) {
    if (order.reduceOnly && !options.supportsReduceOnly)
        add("order.reduce_only", "Reduce only is not supported for this type of order")
    if (postOnly && !options.supportsPostOnly)
        add("$at.post_only", "Post only is not supported for this type of order")
    if (timeInForce !in options.supportedTimeInForce)
        add("$at.time_in_force", "$timeInForce is not supported for this type of order")
  }

  fun sizing(
      order: NewOrder,
      at: String,
      sizing: MarketSizing,
      support: MarketOrderSizingSupport,
      sizeRules: SizeConstraints?,
      notionalRules: NotionalConstraints?,
  ) {
    val offered = if (order.side == OrderSide.BUY) support.buy else support.sell
    when (sizing) {
      is MarketSizing.Size ->
          if (MarketOrderSizingType.SIZE !in offered)
              add("$at.sizing.size", "A market order to ${order.side} cannot be given as a size")
          else sizeRules?.let { size("$at.sizing.size", sizing.size, it) }
      is MarketSizing.Notional ->
          if (MarketOrderSizingType.NOTIONAL !in offered)
              add(
                  "$at.sizing.notional",
                  "A market order to ${order.side} cannot be given as a notional")
          else
              notionalRules?.let { rules ->
                val path = "$at.sizing.notional"
                rules.increment?.let { increment(path, "The notional", sizing.notional, it) }
                least(path, "The notional", sizing.notional, rules.min)
              }
    }
  }

  fun marketOptions(
      order: NewOrder,
      at: String,
      timeInForce: MarketOrderTif,
      options: MarketOrderOptionSupport,
  ) {
    if (timeInForce !in options.supportedTimeInForce)
        add("$at.time_in_force", "$timeInForce is not supported for this type of order")
    if (order.reduceOnly && !options.supportsReduceOnly)
        add("order.reduce_only", "Reduce only is not supported for this type of order")
  }

  fun trigger(order: NewOrder, at: String, trigger: Trigger, support: TriggerOrderSupport) {
    increment("$at.trigger.price", "The trigger price", trigger.price, support.price.increment)
    val conditions =
        if (order.side == OrderSide.BUY) support.buyConditions else support.sellConditions
    val condition = trigger.condition
    if (condition == null)
        add("$at.trigger.condition", "A trigger on an order you submit must state its condition")
    else if (condition !in conditions)
        add(
            "$at.trigger.condition",
            "$condition is not supported for an order to ${order.side}; supported: $conditions")
    val reference = trigger.reference
    when (val policy = support.referencePrice) {
      is TriggerReferencePricePolicy.HostSelected ->
          if (reference != null)
              add(
                  "$at.trigger.reference",
                  "In this market the host chooses the trigger's reference price, so do not set it")
      is TriggerReferencePricePolicy.UserSelectable ->
          if (reference == null)
              add(
                  "$at.trigger.reference",
                  "A trigger needs a reference price in this market; supported: ${policy.prices}")
          else if (reference !in policy.prices)
              add(
                  "$at.trigger.reference",
                  "$reference is not supported in this market; supported: ${policy.prices}")
    }
  }

  private fun size(path: String, size: BigDecimal, rules: SizeConstraints) {
    increment(path, "The size", size, rules.increment)
    least(path, "The size", size, rules.min)
  }

  private fun increment(path: String, what: String, value: BigDecimal, increment: BigDecimal) {
    // An increment of zero or less sets no rule, because nothing can be a multiple of it.
    if (increment.signum() > 0 && value.remainder(increment).signum() != 0)
        add(path, "$what must be a multiple of ${increment.toPlainString()}")
  }

  private fun least(path: String, what: String, value: BigDecimal, least: BigDecimal?) {
    if (least != null && value < least) add(path, "$what must be at least ${least.toPlainString()}")
  }
}

/**
 * The value of [size] contracts at [price], in the quote asset. A contract sized in the base asset
 * is worth its [contractSize] times the price. A contract sized in the quote asset is worth its
 * [contractSize]. Null when the contract is sized in any other asset, because the value cannot then
 * be worked out.
 */
fun ContractDetails.quoteValue(
    instrument: Instrument,
    price: BigDecimal,
    size: BigDecimal
): BigDecimal? =
    when (contractSizeAsset) {
      instrument.base -> price.multiply(size).multiply(contractSize)
      instrument.quote -> size.multiply(contractSize)
      else -> null
    }

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when [order] has a client order ID and the host does not
 * accept client order IDs.
 */
fun HostCapabilities.requireSubmitOrder(order: NewOrder) {
  if (order.clientOrderId != null && !submitOrder.supportsClientOrderId)
      notSupported("a client order ID on an order")
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host cannot read an order by this kind of
 * identifier.
 */
fun HostCapabilities.requireGetOrder(order: OrderIdentifier) =
    require("reading an order", order, getOrder.supportsByClientOrderId) {
      getOrder.supportsByClientOrderIdForInstrument
    }

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host cannot read several orders by this kind of
 * identifier.
 */
fun HostCapabilities.requireGetOrders(orders: OrderIdentifiers) =
    require(
        "reading orders",
        orders,
        getOrders.supportsByIds,
        getOrders.supportsByClientOrderIds,
        getOrders.supportsByClientOrderIdsForInstrument)

/** Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not list open orders in [scope]. */
fun HostCapabilities.requireListOpenOrders(scope: OrdersScope) {
  val capability =
      when (scope) {
        OrdersScope.Global -> listOpenOrders.global
        is OrdersScope.ByInstrument -> listOpenOrders.byInstrument
      }
  if (!capability.supported) notSupported("listing open orders ${scope.words()}")
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not list the closed orders that [query]
 * asks for.
 */
fun HostCapabilities.requireListClosedOrders(query: ClosedOrdersQuery) {
  val global = query.scope is OrdersScope.Global
  val listing = listClosedOrders
  val capability =
      when (query.bound) {
        null -> if (global) listing.global else listing.byInstrument
        is TimeBound.Before -> if (global) listing.globalBefore else listing.byInstrumentBefore
        is TimeBound.After -> if (global) listing.globalAfter else listing.byInstrumentAfter
      }
  if (!capability.supported) {
    val bound =
        when (query.bound) {
          null -> ""
          is TimeBound.Before -> " before a time"
          is TimeBound.After -> " after a time"
        }
    notSupported("listing closed orders ${query.scope.words()}$bound")
  }
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not list the fills that [query] asks
 * for.
 */
fun HostCapabilities.requireListFills(query: FillsQuery) {
  val (capability, words) =
      when (query) {
        is FillsQuery.ByOrderId -> listFills.byOrderId to "of one order"
        FillsQuery.Global -> listFills.global to "in every market"
        is FillsQuery.ByInstrument -> listFills.byInstrument to "in one market"
      }
  if (!capability.supported) notSupported("listing the fills $words")
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host cannot cancel an order by this kind of
 * identifier.
 */
fun HostCapabilities.requireCancelOrder(order: OrderIdentifier) =
    require("cancelling an order", order, cancelOrder.supportsByClientOrderId) {
      cancelOrder.supportsByClientOrderIdForInstrument
    }

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host cannot cancel several orders by this kind of
 * identifier.
 */
fun HostCapabilities.requireCancelOrders(orders: OrderIdentifiers) =
    require(
        "cancelling orders",
        orders,
        cancelOrders.supportsByIds,
        cancelOrders.supportsByClientOrderIds,
        cancelOrders.supportsByClientOrderIdsForInstrument)

/** Throws with [ErrorCodes.NOT_SUPPORTED] when the host cannot cancel every order in [scope]. */
fun HostCapabilities.requireCancelAllOrders(scope: OrdersScope) {
  val supported =
      when (scope) {
        OrdersScope.Global -> cancelAllOrders.supportsGlobal
        is OrdersScope.ByInstrument -> cancelAllOrders.supportsByInstrument
      }
  if (!supported) notSupported("cancelling every order ${scope.words()}")
}

/**
 * Runs each of [cancels], which together cancel every order in a scope. When one fails, it goes on
 * to the next. If an order is missing or already closed, there is nothing to cancel, so that does
 * not count as a failure. Throws with [ErrorCodes.CANCEL_ALL_FAILED] when any other cancel failed,
 * with an [ExecutionError.Issue] for each.
 */
suspend fun cancelEach(cancels: List<suspend () -> Unit>) {
  val failures = mutableListOf<Exception>()
  for (cancel in cancels) {
    try {
      cancel()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      val code = (e as? ExecutionHostException)?.error?.code
      if (code != ErrorCodes.ORDER_NOT_FOUND && code != ErrorCodes.ORDER_ALREADY_CLOSED)
          failures += e
    }
  }
  if (failures.isNotEmpty())
      throw ExecutionHostException(
          ExecutionError(
              code = ErrorCodes.CANCEL_ALL_FAILED,
              message = "Some orders could not be cancelled",
              issues = failures.map { ExecutionError.Issue(null, it.message ?: it.toString()) },
          ),
          failures.first())
}

/**
 * An order can always be identified by its ID. The host declares whether it supports the other two
 * ways.
 */
private inline fun require(
    what: String,
    order: OrderIdentifier,
    byClientOrderId: Boolean,
    byClientOrderIdForInstrument: () -> Boolean,
) {
  when (order) {
    is OrderIdentifier.ById -> Unit
    is OrderIdentifier.ByClientOrderId ->
        if (!byClientOrderId) notSupported("$what by its client order ID")
    is OrderIdentifier.ByClientOrderIdForInstrument ->
        if (!byClientOrderIdForInstrument()) notSupported("$what by its client order ID and market")
  }
}

private fun require(
    what: String,
    orders: OrderIdentifiers,
    byIds: Boolean,
    byClientOrderIds: Boolean,
    byClientOrderIdsForInstrument: Boolean,
) {
  when (orders) {
    is OrderIdentifiers.ByIds -> if (!byIds) notSupported("$what by their IDs")
    is OrderIdentifiers.ByClientOrderIds ->
        if (!byClientOrderIds) notSupported("$what by their client order IDs")
    is OrderIdentifiers.ByClientOrderIdsForInstrument ->
        if (!byClientOrderIdsForInstrument)
            notSupported("$what by their client order IDs and the market they are in")
  }
}

private fun OrdersScope.words() =
    when (this) {
      OrdersScope.Global -> "in every market"
      is OrdersScope.ByInstrument -> "in one market"
    }

private fun notSupported(what: String): Nothing =
    throw ExecutionHostException(
        ExecutionError(ErrorCodes.NOT_SUPPORTED, "The host does not support $what"))
