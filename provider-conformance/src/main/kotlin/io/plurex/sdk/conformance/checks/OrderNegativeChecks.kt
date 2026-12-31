package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * A check of an order that the host must refuse. The order is priced to rest, so that if a host
 * wrongly accepts it, there is only an order to cancel. The rollback cancels it.
 */
abstract class RefusedOrderCheck(name: String) : OrderPlacingCheck(name) {
  /**
   * A limit order that rests in [market], of [size] at [price], with no other options by default.
   */
  protected fun limit(
      market: Market,
      side: OrderSide,
      size: BigDecimal,
      price: BigDecimal,
      reduceOnly: Boolean = false,
      positionEffect: PositionEffect? = null,
      clientOrderId: String? = null,
  ) =
      NewOrder(
          instrument = market.instrument,
          side = side,
          clientOrderId = clientOrderId,
          reduceOnly = reduceOnly,
          positionEffect = positionEffect,
          type = NewOrder.Limit(size, price, LimitOrderTif.GTC, postOnly = false),
      )

  /**
   * Submits an order that must be refused. If the host accepts it, returns a description of the
   * order.
   */
  protected suspend fun CheckContext.taken(order: NewOrder): String =
      submit(order).let { "order ${it.id}, ${it.state}" }

  protected fun requireResting(market: Market) {
    if (LimitOrderTif.GTC !in market.orderTypes.limit.options.supportedTimeInForce)
        skip(
            SkipClass.NOT_DECLARED,
            "${market.instrument} does not declare limit orders that rest until cancelled (GTC)")
  }
}

/** An order whose size is below the market's minimum size is refused with VALIDATION_FAILED. */
class OrderMinimumSizeCheck(private val market: Market) :
    RefusedOrderCheck("A size below the minimum size is refused in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    requireResting(market)
    val sizes = market.orderTypes.limit.size
    val least =
        sizes.min
            ?: skip(SkipClass.NOT_DECLARED, "${market.instrument} does not publish a minimum size")
    val size = (least - sizes.increment).roundTo(sizes.increment, RoundingMode.DOWN)
    if (size.signum() <= 0)
        skip(
            SkipClass.NOTHING_TO_CHECK,
            "The minimum size of ${market.instrument} is its size increment, so no " +
                "size is below it")
    val side = context.fundedSide(market)
    val price = context.restingLimitPrice(market, side)
    expectValidationFailure(
        "A limit order of $size, below a minimum of $least", inOneField = true) {
          with(context) { taken(limit(market, side, size, price)) }
        }
    return "$size refused"
  }
}

/**
 * An order whose size is not a multiple of the market's size increment is refused with
 * VALIDATION_FAILED.
 */
class OrderSizeIncrementCheck(private val market: Market) :
    RefusedOrderCheck(
        "A size that is not a multiple of the size increment is refused in " +
            "${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    requireResting(market)
    val side = context.fundedSide(market)
    val price = context.restingLimitPrice(market, side)
    val increment = market.orderTypes.limit.size.increment
    val size = market.smallestLimitSize(price) + increment.divide(BigDecimal(2))
    expectValidationFailure(
        "A limit order of $size, which is not a multiple of the size increment $increment",
        inOneField = true) {
          with(context) { taken(limit(market, side, size, price)) }
        }
    return "$size refused"
  }
}

/**
 * An order whose price is not a multiple of the market's price increment is refused with
 * VALIDATION_FAILED.
 */
class OrderPriceIncrementCheck(private val market: Market) :
    RefusedOrderCheck(
        "A price that is not a multiple of the price increment is refused in " +
            "${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    requireResting(market)
    val side = context.fundedSide(market)
    val onIncrement = context.restingLimitPrice(market, side)
    val increment = market.orderTypes.limit.price.increment
    // Half an increment further from the market, so that the order rests if it is accepted.
    val half = increment.divide(BigDecimal(2))
    val price = if (side == OrderSide.BUY) onIncrement - half else onIncrement + half
    if (price.signum() <= 0)
        skip(
            SkipClass.NOTHING_TO_CHECK,
            "There is no price above zero to try that is not a multiple of the price " +
                "increment")
    val size = market.smallestLimitSize(onIncrement).multiply(BigDecimal(2))
    expectValidationFailure(
        "A limit order at $price, which is not a multiple of the price increment $increment",
        inOneField = true) {
          with(context) { taken(limit(market, side, size, price)) }
        }
    return "$price refused"
  }
}

/**
 * An order whose value is below the market's minimum is refused with VALIDATION_FAILED, even when
 * its size and its price are both valid.
 */
class OrderMinimumValueCheck(private val market: Market) :
    RefusedOrderCheck("A value below the minimum value is refused in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    requireResting(market)
    val instrument = market.instrument
    val spec = market.orderTypes.limit
    val least =
        spec.value.min
            ?: skip(SkipClass.NOT_DECLARED, "$instrument does not publish a minimum value")
    val size = spec.size.min?.roundTo(spec.size.increment, RoundingMode.UP) ?: spec.size.increment
    val resting = context.restingLimitPrice(market, OrderSide.BUY)
    fun value(price: BigDecimal) = market.contractDetails.quoteValue(instrument, price, size)
    val atResting =
        value(resting)
            ?: skip(
                SkipClass.CIRCUMSTANCE,
                "The value of an order in $instrument cannot be calculated from its contract")
    // A buy rests at any price below the market, so lower the price until the value is below the
    // minimum.
    val price =
        if (atResting < least) resting
        else {
          val half =
              least.divide(BigDecimal(2)).multiply(resting).divide(atResting, MathContext.DECIMAL64)
          half.roundTo(spec.price.increment, RoundingMode.DOWN)
        }
    val short = if (price.signum() > 0) value(price) else null
    if (short == null || short >= least)
        skip(
            SkipClass.NOTHING_TO_CHECK,
            "No order that follows the size and price rules of $instrument has a value " +
                "below $least")
    expectValidationFailure(
        "A limit order of $size at $price, with a value of $short, below the minimum " +
            "value of $least",
        inOneField = false) {
          with(context) { taken(limit(market, OrderSide.BUY, size, price)) }
        }
    return "$size at $price, with a value of $short, refused"
  }
}

/**
 * An order whose options contradict each other or the market is refused with VALIDATION_FAILED. The
 * check tries an order that opens a position but is reduce only, or an order with a position effect
 * if the market has none. It also tries a reduce-only order if the market does not support reduce
 * only.
 */
class OrderPositionEffectCheck(private val market: Market) :
    RefusedOrderCheck(
        "A position effect or reduce only setting that the market does not declare is " +
            "refused in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    requireResting(market)
    val options = market.orderTypes.limit.options
    val side = context.fundedSide(market)
    val price = context.restingLimitPrice(market, side)
    val size = market.smallestLimitSize(price)
    val refused = mutableListOf<String>()
    if (options.supportsPositionEffect) {
      expectValidationFailure("An order to open a position that is reduce only", false) {
        with(context) {
          taken(limit(market, side, size, price, reduceOnly = true, PositionEffect.OPEN))
        }
      }
      refused += "open with reduce only"
    } else {
      expectValidationFailure(
          "An order with a position effect that the market does not declare", true) {
            with(context) {
              taken(limit(market, side, size, price, positionEffect = PositionEffect.OPEN))
            }
          }
      refused += "a position effect"
    }
    if (!options.supportsReduceOnly) {
      expectValidationFailure(
          "A reduce only order, when the market does not declare reduce only", true) {
            with(context) { taken(limit(market, side, size, price, reduceOnly = true)) }
          }
      refused += "reduce only"
    }
    return "${refused.joinToString()} refused"
  }
}

/**
 * A resting buy order worth twice what the account can fund is refused for insufficient funds. A
 * host can accept an order before its exchange has decided on it. Such a host may report the order
 * as rejected instead.
 */
class InsufficientFundsCheck(private val market: Market) :
    RefusedOrderCheck("An order the account cannot fund is refused in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    requireResting(market)
    val instrument = market.instrument
    val price = context.restingLimitPrice(market, OrderSide.BUY)
    val funds = buyingPower(context, price)
    val beyond = funds.max(BigDecimal.ONE).multiply(BigDecimal(2))
    val sizes = market.orderTypes.limit.size
    val size =
        (market.sizeWorth(beyond, price)
                ?: skip(
                    SkipClass.CIRCUMSTANCE,
                    "The value of an order in $instrument cannot be calculated"))
            .max(market.smallestLimitSize(price))
            .roundTo(sizes.increment, RoundingMode.UP)
    val order = limit(market, OrderSide.BUY, size, price)
    val accepted =
        try {
          with(context) { submit(order) }
        } catch (e: ExecutionHostException) {
          ensure(e.error.code == ErrorCodes.INSUFFICIENT_FUNDS) {
            "A buy of $size at $price, with $funds ${instrument.quote} available: " +
                "expected INSUFFICIENT_FUNDS, but the host answered ${e.error.code}: " +
                "${e.error.message}"
          }
          return "$size at $price refused, with $funds ${instrument.quote} available"
        }
    val settled = context.awaitOrder(accepted.id, "be rejected") { it.state != OrderState.PENDING }
    ensure(settled.state == OrderState.REJECTED) {
      "A buy of $size at $price, with $funds ${instrument.quote} available, was " +
          "accepted and is reported as ${settled.state}"
    }
    working -= accepted.id
    return "$size at $price accepted and then rejected, with $funds ${instrument.quote} available"
  }

  /**
   * The amount, in the quote asset, that the account can buy with in this market at its leverage.
   */
  private suspend fun buyingPower(context: CheckContext, price: BigDecimal): BigDecimal {
    val instrument = market.instrument
    val (collateral, setting) =
        when (val state = context.host.getMarketState(context.credential, instrument)) {
          is MarketState.Spot -> return state.quote.available
          is MarketState.SpotMargin -> state.collateral to state.leverageSetting
          is MarketState.Derivative -> state.collateral to state.leverageSetting
        }
    val leverage =
        when (setting) {
          is MarketLeverageSetting.Enabled -> setting.leverage
          // In a market with no leverage, only the collateral itself can be spent.
          null -> BigDecimal.ONE
          // When leverage is off for the account at the exchange, the setting does not show what
          // the account can fund. It does not mean a leverage of 1.
          MarketLeverageSetting.Disabled ->
              skip(
                  SkipClass.CIRCUMSTANCE,
                  "The leverage of $instrument is off for the account, so it does not " +
                      "show what the account can fund")
          is MarketLeverageSetting.Unknown ->
              skip(
                  SkipClass.CIRCUMSTANCE,
                  "The leverage of $instrument is not known, so what the account can " +
                      "fund is not known either")
        }
    val inQuote =
        when {
          collateral.valueAsset == instrument.quote -> collateral.available
          collateral.valueAsset == instrument.base -> collateral.available.multiply(price)
          collateral.valueAsset in USD_ASSETS && instrument.quote in USD_ASSETS ->
              collateral.available
          else ->
              skip(
                  SkipClass.CIRCUMSTANCE,
                  "The collateral of $instrument is valued in " +
                      "${collateral.valueAsset}, which cannot be compared with the value " +
                      "of an order")
        }
    return inQuote.multiply(leverage)
  }

  private companion object {
    val USD_ASSETS = setOf("USD", "USDT", "USDC")
  }
}

/**
 * While an order is open, another order with the same client order ID is refused as a duplicate.
 */
class DuplicateClientOrderIdCheck(private val market: Market) :
    RefusedOrderCheck(
        "A client order ID already on an open order is refused in ${market.instrument}") {
  override suspend fun perform(context: CheckContext): String {
    if (!context.host.host.capabilities.submitOrder.supportsClientOrderId)
        skip(SkipClass.NOT_DECLARED, "The host does not declare a client order ID on an order")
    val first = with(context) { rest(market) }
    context.awaitResting(first.id)
    expectError(
        ErrorCodes.DUPLICATE_CLIENT_ORDER_ID,
        "A second order with the client order ID ${first.clientOrderId}") {
          with(context) { taken(first.submitted) }
        }
    with(context) { cancelRested(first) }
    return "${first.clientOrderId} refused on a second order"
  }
}

/** An order in a market that the host does not list is refused with NOT_FOUND. */
class UnknownMarketOrderCheck :
    RefusedOrderCheck("An order in a market that does not exist is refused") {
  override suspend fun perform(context: CheckContext): String {
    val unknown =
        context.host.host.unknownInstrument()
            ?: skip(
                SkipClass.NOTHING_TO_CHECK,
                "The check knows no made-up market of any kind of instrument the host lists")
    val order =
        NewOrder(
            instrument = unknown,
            side = OrderSide.BUY,
            reduceOnly = false,
            type =
                NewOrder.Limit(BigDecimal.ONE, BigDecimal.ONE, LimitOrderTif.GTC, postOnly = false),
        )
    expectError(ErrorCodes.NOT_FOUND, "An order in $unknown") { with(context) { taken(order) } }
    return "$unknown not found"
  }
}
