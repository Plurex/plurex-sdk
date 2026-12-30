package io.plurex.sdk.conformance

import io.plurex.sdk.execution.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

/** The most pages a listing is followed for before it is taken never to end. */
private const val MOST_PAGES = 1_000

/** Every item of a paged listing, following the cursor to its end. */
suspend fun <T> ExecutionHost.listEvery(page: suspend (cursor: String?) -> Page<T>): List<T> {
  val items = mutableListOf<T>()
  var cursor: String? = null
  repeat(MOST_PAGES) {
    val next = page(cursor)
    items += next.items
    cursor = next.nextCursor ?: return items
  }
  fail(
      "A listing on ${host.id} returned a cursor on each of $MOST_PAGES pages and never " +
          "reached the end")
}

/**
 * Follows a history, page by page, until [enough] holds of what was read or the history ends, and
 * returns what was read. Fails when a cursor repeats, or when the history has neither ended nor
 * given enough within the pages the run allows.
 */
internal suspend fun <T> CheckContext.follow(
    what: String,
    enough: (List<T>) -> Boolean = { false },
    page: suspend (cursor: String?) -> Page<T>,
): List<T> {
  val items = mutableListOf<T>()
  val seen = mutableSetOf<String>()
  var cursor: String? = null
  repeat(config.mostPages) {
    val next = page(cursor)
    items += next.items
    if (enough(items)) return items
    cursor = next.nextCursor ?: return items
    ensure(seen.add(cursor)) { "$what returned the cursor '$cursor' twice" }
  }
  fail("$what returned a cursor on each of ${config.mostPages} pages and never reached the end")
}

internal fun BigDecimal.roundTo(increment: BigDecimal, mode: RoundingMode): BigDecimal =
    divide(increment, 0, mode).multiply(increment)

/** How often a wait of [within] asks again. */
internal fun pollInterval(within: Duration): Duration =
    (within / 20).coerceIn(10.milliseconds, 250.milliseconds)

/**
 * Asks [read] until [done] holds of its answer or the run's patience is out, and returns the last
 * answer either way.
 */
internal suspend fun <T> CheckContext.await(done: (T) -> Boolean, read: suspend () -> T): T {
  val within = config.patience
  val started = TimeSource.Monotonic.markNow()
  while (true) {
    val answer = read()
    if (done(answer) || started.elapsedNow() > within) return answer
    delay(pollInterval(within))
  }
}

internal val CLOSED = setOf(OrderState.FILLED, OrderState.CANCELLED, OrderState.REJECTED)

internal val Order.closed: Boolean
  get() = state in CLOSED

/** The order, or null when the host does not know it, or does not know it yet. */
internal suspend fun CheckContext.readOrder(orderId: String): Order? =
    try {
      host.getOrder(credential, OrderIdentifier.ById(orderId))
    } catch (e: ExecutionHostException) {
      if (e.error.code == ErrorCodes.ORDER_NOT_FOUND) null else throw e
    }

/**
 * Reads an order until [done] holds of it. A host accepts and cancels before its reads show it, so
 * an order that is not found yet, or not [done] yet, is asked for again, and the check fails only
 * when the run's patience is out, saying [what] the order was waited on to do.
 */
internal suspend fun CheckContext.awaitOrder(
    orderId: String,
    what: String,
    done: (Order) -> Boolean,
): Order {
  val last = await({ it != null && done(it) }) { readOrder(orderId) }
  if (last != null && done(last)) return last
  fail(
      "Order $orderId did not $what within ${config.patience}: it is reported as " +
          (last?.state?.toString() ?: ErrorCodes.ORDER_NOT_FOUND))
}

/** The order once the host shows it past pending. */
internal suspend fun CheckContext.awaitSettled(orderId: String): Order =
    awaitOrder(orderId, "leave PENDING") { it.state != OrderState.PENDING }

/** The order once the host shows it filled, cancelled or rejected. */
internal suspend fun CheckContext.awaitClosed(orderId: String): Order =
    awaitOrder(orderId, "close") { it.closed }

/** The order once it rests: past pending, live, with nothing traded. */
internal suspend fun CheckContext.awaitResting(orderId: String): Order {
  val resting = awaitSettled(orderId)
  ensure(resting.state == OrderState.LIVE) {
    "The resting order $orderId is reported as ${resting.state}"
  }
  ensure(resting.sizeTraded.signum() == 0) {
    "The resting order $orderId is reported as having ${resting.sizeTraded} traded"
  }
  return resting
}

/** The order once a cancel the host accepted shows: closed, and as cancelled. */
internal suspend fun CheckContext.awaitCancelled(orderId: String): Order {
  val cancelled = awaitClosed(orderId)
  ensure(cancelled.state == OrderState.CANCELLED) {
    "The cancelled order $orderId is reported as ${cancelled.state}"
  }
  return cancelled
}

/**
 * Cancels each of [orderIds] that may still be working, for a rollback. An order that is closed
 * already needs nothing, and one the host does not show yet is tried again within the run's
 * patience. Throws when one could not be cancelled.
 */
internal suspend fun CheckContext.cancelLeft(orderIds: MutableList<String>) {
  val failures = mutableListOf<String>()
  for (orderId in orderIds.toList()) {
    val refusal =
        await<String?>({ it != ErrorCodes.ORDER_NOT_FOUND }) {
          try {
            host.cancelOrder(credential, OrderIdentifier.ById(orderId))
            null
          } catch (e: ExecutionHostException) {
            e.error.code.takeIf { it != ErrorCodes.ORDER_ALREADY_CLOSED }
          }
        }
    if (refusal == null) orderIds -= orderId else failures += "$orderId: $refusal"
  }
  if (failures.isNotEmpty()) error("Orders could not be cancelled: ${failures.joinToString()}")
}

private val clientOrderIds = AtomicLong()

/** A client order ID no other order of the run has, short and of letters and digits only. */
internal fun clientOrderId(): String =
    "cfm${System.currentTimeMillis().toString(36)}x${clientOrderIds.incrementAndGet()}"

internal suspend fun CheckContext.book(market: Market): TopOfBook =
    topOfBook.topOfBook(market.instrument)

/**
 * A limit price that rests: a fifth away from the top of book, on the side that does not trade, and
 * on the market's price increment.
 */
internal suspend fun CheckContext.restingLimitPrice(market: Market, side: OrderSide): BigDecimal {
  val book = book(market)
  val increment = market.orderTypes.limit.price.increment
  val price =
      when (side) {
        OrderSide.BUY ->
            (book.bid ?: book.ask)
                ?.multiply(BigDecimal("0.8"))
                ?.roundTo(increment, RoundingMode.DOWN)
        OrderSide.SELL ->
            (book.ask ?: book.bid)?.multiply(BigDecimal("1.2"))?.roundTo(increment, RoundingMode.UP)
      }
          ?: skip(
              SkipClass.CIRCUMSTANCE,
              "The top of the order book for ${market.instrument} has no price")
  ensure(price.signum() > 0) {
    "The top of the order book for ${market.instrument} has no price above zero"
  }
  return price
}

/** The price an order to [side] trades at now: the best of the other side of the book. */
internal suspend fun CheckContext.touch(market: Market, side: OrderSide): BigDecimal {
  val book = book(market)
  return (if (side == OrderSide.BUY) book.ask else book.bid)
      ?: skip(
          SkipClass.CIRCUMSTANCE,
          "The top of the order book for ${market.instrument} has no price to trade at")
}

/**
 * A limit price that trades: a tenth of a percent through the touch, so that a book that moves a
 * little between the read and the submit is still crossed. It is no further, because an exchange
 * refuses a limit too far through its last price: Bybit's spot band was under half a percent on
 * 2026-11-29. The limit is a cap, so the fill is at the touch.
 */
internal fun Market.crossingLimitPrice(touch: BigDecimal, side: OrderSide): BigDecimal {
  val increment = orderTypes.limit.price.increment
  return if (side == OrderSide.BUY)
      touch.multiply(BigDecimal("1.001")).roundTo(increment, RoundingMode.UP)
  else touch.multiply(BigDecimal("0.999")).roundTo(increment, RoundingMode.DOWN)
}

/**
 * The size that is worth [value] of the quote asset at [price], by the rule a host's own checks
 * use, [ContractDetails.quoteValue]. Null when the contract is sized in neither asset of its
 * market, where a value cannot be worked out.
 */
internal fun Market.sizeWorth(value: BigDecimal, price: BigDecimal): BigDecimal? {
  val one = contractDetails.quoteValue(instrument, price, BigDecimal.ONE) ?: return null
  if (one.signum() <= 0) return null
  return value.divide(one, 18, RoundingMode.UP)
}

/**
 * The smallest size an order at [price] may have under [sizes] and [values]: the least size, and
 * enough to reach the least value, on the size increment. Where the order's value cannot be worked
 * out, no least value is applied, as a host that checks the order itself applies none.
 */
internal fun Market.smallestSize(
    sizes: SizeConstraints,
    values: ValueConstraints,
    price: BigDecimal,
): BigDecimal {
  val leastSize = sizes.min ?: sizes.increment
  val forValue = values.min?.let { sizeWorth(it, price) } ?: BigDecimal.ZERO
  return leastSize.max(forValue).roundTo(sizes.increment, RoundingMode.UP).max(sizes.increment)
}

/** The smallest size a limit order at [price] may have. */
internal fun Market.smallestLimitSize(price: BigDecimal): BigDecimal =
    smallestSize(orderTypes.limit.size, orderTypes.limit.value, price)

/**
 * The side an order can be funded on. A spot account buys when its quote balance pays for the
 * smallest order at [buyPrice] with a tenth to spare, sells when it does not and holds base, and
 * otherwise buys, so that the host says the account cannot fund it. The tenth is for an exchange
 * that sets aside more than an order's price, as Bybit does for a market order. A derivative
 * account buys.
 */
internal suspend fun CheckContext.fundedSide(
    market: Market,
    buyPrice: BigDecimal? = null
): OrderSide {
  val (base, quote) =
      when (val state = host.getMarketState(credential, market.instrument)) {
        is MarketState.Spot -> state.base to state.quote
        is MarketState.SpotMargin -> state.base to state.quote
        is MarketState.Derivative -> return OrderSide.BUY
      }
  val price = buyPrice ?: restingLimitPrice(market, OrderSide.BUY)
  val cost =
      market.contractDetails.quoteValue(market.instrument, price, market.smallestLimitSize(price))
  return if (cost != null && quote.available < cost * SPARE && base.available.signum() > 0)
      OrderSide.SELL
  else OrderSide.BUY
}

/** What a balance is to cover, over the cost of the order itself. */
private val SPARE = BigDecimal("1.1")

internal fun OrderSide.opposite(): OrderSide =
    if (this == OrderSide.BUY) OrderSide.SELL else OrderSide.BUY

internal fun Instrument.isDerivative(): Boolean = type != InstrumentType.SPOT

/**
 * Whether the account's leverage in [market] can be read: the host has the call, and the market.
 */
internal fun Host.readsLeverage(market: Market): Boolean =
    capabilities.supportsGetMarketLeverage && market.settingSpecs.leverage?.supportsGet == true

internal fun Host.setsLeverage(market: Market): Boolean =
    capabilities.supportsSetMarketLeverage && market.settingSpecs.leverage?.setEffectScope != null

internal fun Host.readsPositionMode(market: Market): Boolean =
    capabilities.supportsGetMarketPositionMode &&
        market.settingSpecs.positionMode?.supportsGet == true

internal fun Host.setsPositionMode(market: Market): Boolean =
    capabilities.supportsSetMarketPositionMode &&
        market.settingSpecs.positionMode?.setEffectScope != null

/** An instrument of a kind the host lists that no host lists a market of. */
internal fun Host.unknownInstrument(): Instrument? =
    when {
      InstrumentType.SPOT in supportedInstrumentTypes -> Instrument.Spot("NONEXISTENT", "UNKNOWN")
      InstrumentType.PERP in supportedInstrumentTypes -> Instrument.Perp("NONEXISTENT", "UNKNOWN")
      InstrumentType.PERP_INV in supportedInstrumentTypes ->
          Instrument.PerpInv("NONEXISTENT", "UNKNOWN")
      else -> null
    }

/**
 * What of [order] differs from what was submitted as [submitted], or null. Decimals by value. An
 * option the host does not report, a trigger's condition among them, is not compared: it may be
 * absent, and is never wrong when present.
 */
internal fun echoFault(submitted: NewOrder, order: Order): String? {
  if (order.instrument != submitted.instrument)
      return "submitted in ${submitted.instrument}, reported as being in ${order.instrument}"
  if (order.side != submitted.side)
      return "submitted as ${submitted.side}, reported as ${order.side}"
  if (order.clientOrderId != null && order.clientOrderId != submitted.clientOrderId)
      return "submitted as ${submitted.clientOrderId}, reported as ${order.clientOrderId}"
  if (order.reduceOnly != null && order.reduceOnly != submitted.reduceOnly)
      return "submitted with reduce only ${submitted.reduceOnly}, reported with reduce only " +
          "${order.reduceOnly}"
  if (order.positionEffect != null && order.positionEffect != submitted.positionEffect)
      return "submitted with position effect ${submitted.positionEffect}, reported with " +
          "position effect ${order.positionEffect}"
  fun <T> differs(reported: T?, sent: T): Boolean = reported != null && reported != sent
  fun off(reported: BigDecimal, sent: BigDecimal): Boolean = reported.compareTo(sent) != 0
  fun triggerDiffers(reported: Trigger, sent: Trigger): Boolean =
      off(reported.price, sent.price) ||
          differs(reported.condition, sent.condition) ||
          (sent.reference != null && differs(reported.reference, sent.reference))
  fun sizingDiffers(reported: MarketSizing?, sent: MarketSizing): Boolean =
      when (reported) {
        null -> false
        is MarketSizing.Size -> sent !is MarketSizing.Size || off(reported.size, sent.size)
        // A host with no notional increment may round what it accepts.
        is MarketSizing.Notional ->
            sent !is MarketSizing.Notional ||
                (reported.notional - sent.notional).abs() >
                    sent.notional.multiply(BigDecimal("0.01"))
      }
  val sent = submitted.type
  val reported = order.type
  val same =
      when (sent) {
        is NewOrder.Limit ->
            reported is Order.Limit &&
                !off(reported.size, sent.size) &&
                !off(reported.price, sent.price) &&
                !differs(reported.timeInForce, sent.timeInForce) &&
                !differs(reported.postOnly, sent.postOnly)
        is NewOrder.TriggerLimit ->
            reported is Order.TriggerLimit &&
                !off(reported.size, sent.size) &&
                !off(reported.price, sent.price) &&
                !differs(reported.timeInForce, sent.timeInForce) &&
                !differs(reported.postOnly, sent.postOnly) &&
                !triggerDiffers(reported.trigger, sent.trigger)
        is NewOrder.Market ->
            reported is Order.Market &&
                !sizingDiffers(reported.sizing, sent.sizing) &&
                !differs(reported.timeInForce, sent.timeInForce)
        is NewOrder.TriggerMarket ->
            reported is Order.TriggerMarket &&
                !sizingDiffers(reported.sizing, sent.sizing) &&
                !differs(reported.timeInForce, sent.timeInForce) &&
                !triggerDiffers(reported.trigger, sent.trigger)
      }
  return if (same) null else "submitted $sent, reported $reported"
}

/** Holds [order] to being the order that was submitted, wherever the host reports what was. */
internal fun ensureEchoes(submitted: NewOrder, order: Order, where: String) {
  echoFault(submitted, order)?.let { fail("Order ${order.id}, $where: $it") }
}
