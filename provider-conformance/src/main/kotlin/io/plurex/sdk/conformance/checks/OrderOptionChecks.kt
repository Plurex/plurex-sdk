package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import java.math.BigDecimal

/**
 * A command that the host does not support is refused with NOT_SUPPORTED. The check tries each way
 * of cancelling that the host does not declare, and each setting that a market does not let the
 * account set. The orders named do not exist, and a setting that can be read is set to the value it
 * has. A setting that cannot be read is set to a leverage of 1 or to netting, so a host that
 * wrongly accepts it may have changed the account's. Cancelling every order is tried only when the
 * run has the account to itself, and the check is otherwise skipped after the rest was tried.
 */
class UnsupportedCommandsCheck :
    Check("A command that is not supported is refused with NOT_SUPPORTED", CheckScope.ORDERS) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val credential = context.credential
    val capabilities = host.host.capabilities
    val named = "conformance"
    val alone = context.config.exclusiveAccount
    val commands =
        buildList<Pair<String, suspend () -> Any?>> {
          fun unless(supported: Boolean, what: String, command: suspend () -> Any?) {
            if (!supported) add(what to command)
          }
          val one = capabilities.cancelOrder
          val several = capabilities.cancelOrders
          val all = capabilities.cancelAllOrders
          unless(one.supportsByClientOrderId, "cancelOrder by client order ID") {
            host.cancelOrder(credential, OrderIdentifier.ByClientOrderId(named))
          }
          unless(several.supportsByIds, "cancelOrders by IDs") {
            host.cancelOrders(credential, OrderIdentifiers.ByIds(listOf("1")))
          }
          unless(several.supportsByClientOrderIds, "cancelOrders by client order IDs") {
            host.cancelOrders(credential, OrderIdentifiers.ByClientOrderIds(listOf(named)))
          }
          if (alone)
              unless(all.supportsGlobal, "cancelAllOrders, every market") {
                host.cancelAllOrders(credential, OrdersScope.Global)
              }
          context.markets.firstOrNull()?.instrument?.let { instrument ->
            unless(
                one.supportsByClientOrderIdForInstrument,
                "cancelOrder by client order ID in one market") {
                  host.cancelOrder(
                      credential, OrderIdentifier.ByClientOrderIdForInstrument(instrument, named))
                }
            unless(
                several.supportsByClientOrderIdsForInstrument,
                "cancelOrders by client order IDs in one market") {
                  host.cancelOrders(
                      credential,
                      OrderIdentifiers.ByClientOrderIdsForInstrument(instrument, listOf(named)))
                }
            if (alone)
                unless(all.supportsByInstrument, "cancelAllOrders, one market") {
                  host.cancelAllOrders(credential, OrdersScope.ByInstrument(instrument))
                }
          }
          for (market in context.markets) {
            val instrument = market.instrument
            unless(host.host.setsLeverage(market), "setMarketLeverage in $instrument") {
              val now =
                  if (host.host.readsLeverage(market))
                      host.getMarketLeverage(credential, instrument)
                  else null
              host.setMarketLeverage(
                  credential,
                  instrument,
                  (now as? MarketLeverageSetting.Enabled)?.leverage ?: BigDecimal.ONE)
            }
            unless(host.host.setsPositionMode(market), "setMarketPositionMode in $instrument") {
              val now =
                  if (host.host.readsPositionMode(market))
                      host.getMarketPositionMode(credential, instrument)
                  else PositionMode.NETTING
              host.setMarketPositionMode(credential, instrument, now)
            }
          }
        }
    for ((what, command) in commands) expectError(ErrorCodes.NOT_SUPPORTED, what, command)
    val cancelsAll = capabilities.cancelAllOrders
    if (!alone && !(cancelsAll.supportsGlobal && cancelsAll.supportsByInstrument))
        skip(
            SkipClass.SHARED_ACCOUNT,
            "${commands.size} unsupported commands refused, but cancelAllOrders was not tried: the " +
                "run does not have the account to itself (config.exclusiveAccount is off)")
    return "${commands.size} unsupported commands refused"
  }
}

/**
 * An order that uses something the market does not declare is refused. The check tries a client
 * order ID and a trigger limit order, which are refused with NOT_SUPPORTED, and each time in force
 * and post only, which are refused with VALIDATION_FAILED. Every order is priced to rest, so a host
 * that wrongly accepts one does not trade. [UnofferedMarketOrderCheck] covers the orders that would
 * trade.
 */
class UnofferedOrderOptionCheck(private val market: Market) :
    RefusedOrderCheck("An order option ${market.instrument} does not declare is refused") {
  override suspend fun perform(context: CheckContext): String {
    val types = market.orderTypes
    val options = types.limit.options
    val triggers = types.triggerLimit
    val refused = mutableListOf<String>()
    val side = context.fundedSide(market)
    val price = context.restingLimitPrice(market, side)
    val size = market.smallestLimitSize(price)
    val tif =
        LimitOrderTif.GTC.takeIf { it in options.supportedTimeInForce }
            ?: options.supportedTimeInForce.first()
    val plain = NewOrder.Limit(size, price, tif, postOnly = false)
    val resting = limit(market, side, size, price).copy(type = plain)

    suspend fun refuses(what: String, type: NewOrder.Type) {
      expectValidationFailure("An order that is $what, in a market without it", true) {
        with(context) { taken(resting.copy(type = type)) }
      }
      refused += what
    }
    if (!context.host.host.capabilities.submitOrder.supportsClientOrderId) {
      expectError(
          ErrorCodes.NOT_SUPPORTED, "A client order ID, on a host that does not declare one") {
            with(context) { taken(resting.copy(clientOrderId = clientOrderId())) }
          }
      refused += "a client order ID"
    }
    for (other in LimitOrderTif.entries - options.supportedTimeInForce.toSet()) refuses(
        "limit $other", plain.copy(timeInForce = other))
    if (!options.supportsPostOnly) refuses("limit post only", plain.copy(postOnly = true))
    if (triggers == null) {
      // The trigger is at the limit price, a fifth away from the market.
      val condition =
          if (side == OrderSide.BUY) TriggerCondition.REF_PRICE_LTE
          else TriggerCondition.REF_PRICE_GTE
      val order =
          NewOrder.TriggerLimit(
              size,
              price,
              LimitOrderTif.GTC,
              postOnly = false,
              trigger = Trigger(price, condition, null))
      expectError(
          ErrorCodes.NOT_SUPPORTED, "A trigger limit order, in a market that does not declare it") {
            with(context) { taken(resting.copy(type = order)) }
          }
      refused += "a trigger limit order"
    } else {
      val order = context.restingTriggerLimit(market, triggers, side)
      for (other in LimitOrderTif.entries - triggers.options.supportedTimeInForce.toSet()) refuses(
          "trigger limit $other", order.copy(timeInForce = other))
      if (!triggers.options.supportsPostOnly)
          refuses("trigger limit post only", order.copy(postOnly = true))
    }
    if (refused.isEmpty())
        skip(
            SkipClass.NOTHING_TO_CHECK,
            "${market.instrument} declares every option of a limit order, so there is none to refuse")
    return "${refused.joinToString()} refused"
  }
}

/**
 * A market order or a trigger market order that the market does not declare is refused with
 * NOT_SUPPORTED. If the market declares market orders, each time in force and each way of sizing
 * that it does not declare is refused with VALIDATION_FAILED. A host that wrongly accepts a market
 * order trades it, so the check is skipped when the run does not allow orders to trade, and the
 * rollback trades it back.
 */
class UnofferedMarketOrderCheck(market: Market) :
    TradingCheck("A market order ${market.instrument} does not declare is refused", market) {
  override suspend fun perform(context: CheckContext): String =
      with(context) {
        requireTrading()
        val instrument = market.instrument
        val refused = mutableListOf<String>()
        val side = fundedSide(market, book(market).ask)
        val touch = touch(market, side)
        val size = market.smallestLimitSize(touch)
        fun order(type: NewOrder.Type) =
            NewOrder(instrument, side, reduceOnly = false, positionEffect = null, type = type)
        suspend fun taken(type: NewOrder.Type): String {
          val accepted = submit(order(type))
          toUnwind += accepted.id to null
          return "order ${accepted.id}, ${accepted.state}"
        }

        val spec = market.orderTypes.market
        if (spec == null) {
          expectError(
              ErrorCodes.NOT_SUPPORTED, "A market order, in a market that does not declare it") {
                taken(NewOrder.Market(MarketSizing.Size(size), MarketOrderTif.IOC))
              }
          refused += "a market order"
        } else {
          val offered =
              if (side == OrderSide.BUY) spec.sizingSupport.buy else spec.sizingSupport.sell
          val plain = (tradingOrder(side, size = null).type as NewOrder.Market)
          for (tif in MarketOrderTif.entries - spec.options.supportedTimeInForce.toSet()) {
            expectValidationFailure("A market order that is $tif, in a market without it", true) {
              taken(plain.copy(timeInForce = tif))
            }
            refused += "$tif"
          }
          for (way in MarketOrderSizingType.entries - offered.toSet()) {
            val sizing =
                when (way) {
                  MarketOrderSizingType.SIZE -> MarketSizing.Size(size)
                  MarketOrderSizingType.NOTIONAL ->
                      MarketSizing.Notional(
                          market.contractDetails.quoteValue(instrument, touch, size) ?: continue)
                }
            expectValidationFailure(
                "A market order to $side by $way, in a market without it", true) {
                  taken(plain.copy(sizing = sizing))
                }
            refused += "$side by $way"
          }
        }
        if (market.orderTypes.triggerMarket == null) {
          val condition =
              if (side == OrderSide.BUY) TriggerCondition.REF_PRICE_LTE
              else TriggerCondition.REF_PRICE_GTE
          val trigger = Trigger(restingLimitPrice(market, side), condition, null)
          expectError(
              ErrorCodes.NOT_SUPPORTED,
              "A trigger market order, in a market that does not declare it") {
                taken(NewOrder.TriggerMarket(MarketSizing.Size(size), MarketOrderTif.IOC, trigger))
              }
          refused += "a trigger market order"
        }
        if (refused.isEmpty())
            skip(
                SkipClass.NOTHING_TO_CHECK,
                "$instrument declares every kind of market order, so there is none to refuse")
        "${refused.joinToString()} refused"
      }
}

/** A post only order priced to rest is accepted, rests as post only, and is then cancelled. */
class PostOnlyOrderCheck(private val market: Market) :
    OrderPlacingCheck("A post only order rests and is cancelled in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    requirePostOnly(market)
    val rested = with(context) { rest(market, postOnly = true) }
    ensureEchoes(rested.submitted, rested.order, "as accepted")
    ensureEchoes(rested.submitted, context.awaitResting(rested.id), "as read")
    ensureEchoes(rested.submitted, with(context) { cancelRested(rested) }, "as read once cancelled")
    return "${rested.submitted.side}, order ${rested.id}"
  }
}

/**
 * A post only order priced past the top of the order book never trades. The host refuses it with
 * REJECTED, or accepts it and then closes it with nothing traded. A host that gets this wrong
 * trades it, so the check is skipped when the run does not allow orders to trade, and the rollback
 * trades it back.
 */
class PostOnlyOrderAtTheTouchCheck(market: Market) :
    TradingCheck("A post only order that would trade is refused in ${market.instrument}", market) {
  override suspend fun perform(context: CheckContext): String =
      with(context) {
        requireTrading()
        requirePostOnly(market)
        val side = fundedSide(market, book(market).ask)
        val price = market.crossingLimitPrice(touch(market, side), side)
        val order =
            NewOrder(
                instrument = market.instrument,
                side = side,
                clientOrderId =
                    clientOrderId().takeIf {
                      host.host.capabilities.submitOrder.supportsClientOrderId
                    },
                reduceOnly = false,
                type =
                    NewOrder.Limit(
                        market.smallestLimitSize(price), price, LimitOrderTif.GTC, postOnly = true))
        val accepted =
            try {
              submit(order)
            } catch (e: ExecutionHostException) {
              ensure(e.error.code == ErrorCodes.REJECTED) {
                "A post only $side at $price, past the touch: expected REJECTED, but the host " +
                    "answered ${e.error.inFull()}"
              }
              return@with "$side at $price refused"
            }
        toUnwind += accepted.id to null
        val closed = awaitClosed(accepted.id)
        working -= accepted.id
        ensure(closed.sizeTraded.signum() == 0 && closed.state != OrderState.FILLED) {
          "A post only $side at $price, past the touch, traded ${closed.sizeTraded}"
        }
        "$side at $price accepted and then ${closed.state}, order ${closed.id}"
      }
}

/**
 * An order that must trade at once or not at all, priced where nobody trades, neither trades nor
 * rests. The host refuses it with REJECTED, or accepts it and then closes it with nothing traded.
 * The check tries immediate or cancel and fill or kill, as the market declares them. If a host that
 * gets this wrong trades one, the rollback trades it back.
 */
class UnfilledLimitOrderCheck(market: Market) :
    TradingCheck(
        "A limit order that cannot trade at once does not rest in ${market.instrument}", market) {
  override suspend fun perform(context: CheckContext): String =
      with(context) {
        val declared =
            listOf(LimitOrderTif.IOC, LimitOrderTif.FOK).filter {
              it in market.orderTypes.limit.options.supportedTimeInForce
            }
        if (declared.isEmpty())
            skip(
                SkipClass.NOT_DECLARED,
                "${market.instrument} declares neither immediate or cancel nor fill or kill")
        val side = fundedSide(market)
        val price = restingLimitPrice(market, side)
        rememberPosition()
        val ended = mutableListOf<String>()
        for (tif in declared) {
          val order =
              NewOrder(
                  instrument = market.instrument,
                  side = side,
                  clientOrderId =
                      clientOrderId().takeIf {
                        host.host.capabilities.submitOrder.supportsClientOrderId
                      },
                  reduceOnly = false,
                  type =
                      NewOrder.Limit(market.smallestLimitSize(price), price, tif, postOnly = false))
          val accepted =
              try {
                submit(order)
              } catch (e: ExecutionHostException) {
                ensure(e.error.code == ErrorCodes.REJECTED) {
                  "A $tif order at $price, where nobody trades: expected REJECTED, but the host " +
                      "answered ${e.error.inFull()}"
                }
                ended += "$tif refused"
                continue
              }
          toUnwind += accepted.id to null
          ensureEchoes(order, accepted, "as accepted")
          val closed = awaitClosed(accepted.id)
          working -= accepted.id
          ensure(closed.sizeTraded.signum() == 0 && closed.state != OrderState.FILLED) {
            "A $tif order at $price, a fifth away from the market, traded ${closed.sizeTraded}"
          }
          toUnwind.removeAll { (id, _) -> id == accepted.id }
          ensureEchoes(order, closed, "as read once closed")
          if (closed.state == OrderState.CANCELLED)
              ledger.record(closed.id, market.instrument, OrderEvent.CREATED, OrderEvent.CANCELLED)
          ended += "$tif ${closed.state}"
        }
        "$side at $price: ${ended.joinToString()}"
      }
}

/**
 * A fill or kill order that the book can fill trades its whole size. The check tries a limit order
 * priced past the top of the order book, and a market order, as the market declares them. Each is
 * traded back before the next.
 */
class FillOrKillOrderCheck(market: Market) :
    TradingCheck("A fill or kill order trades its whole size in ${market.instrument}", market) {
  override suspend fun perform(context: CheckContext): String =
      with(context) {
        requireTrading()
        val limit = LimitOrderTif.FOK in market.orderTypes.limit.options.supportedTimeInForce
        val spec = market.orderTypes.market
        val atMarket = spec != null && MarketOrderTif.FOK in spec.options.supportedTimeInForce
        if (!limit && !atMarket)
            skip(SkipClass.NOT_DECLARED, "${market.instrument} does not declare fill or kill")
        val done = mutableListOf<String>()
        for (asLimit in listOf(true, false)) {
          if (!(if (asLimit) limit else atMarket)) continue
          val side = fundedSide(market, book(market).ask)
          val order =
              tradingOrder(side, size = null, asLimit = asLimit).let {
                it.copy(
                    type =
                        when (val type = it.type) {
                          is NewOrder.Limit -> type.copy(timeInForce = LimitOrderTif.FOK)
                          is NewOrder.Market -> type.copy(timeInForce = MarketOrderTif.FOK)
                          else -> type
                        })
              }
          val traded = trade(order, echoed = true)
          ensure(traded.state == OrderState.FILLED) {
            "A fill or kill order that traded ${traded.sizeTraded} is reported as ${traded.state}"
          }
          val whole =
              when (val type = order.type) {
                is NewOrder.Limit -> type.size
                is NewOrder.Market -> (type.sizing as? MarketSizing.Size)?.size
                else -> null
              }
          ensure(whole == null || traded.sizeTraded.compareTo(whole) == 0) {
            "A fill or kill order of $whole traded ${traded.sizeTraded}"
          }
          tradeBack(traded)
          done += "${if (asLimit) "limit" else "market"} $side ${traded.sizeTraded}"
        }
        done.joinToString()
      }
}

private fun requirePostOnly(market: Market) {
  val options = market.orderTypes.limit.options
  if (!options.supportsPostOnly || LimitOrderTif.GTC !in options.supportedTimeInForce)
      skip(
          SkipClass.NOT_DECLARED,
          "${market.instrument} does not declare post only orders that rest until cancelled (GTC)")
}
