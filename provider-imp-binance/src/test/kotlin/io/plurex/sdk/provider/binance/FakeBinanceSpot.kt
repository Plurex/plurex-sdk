package io.plurex.sdk.provider.binance

import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The spot account of the in-memory Binance, with its balances, the amounts locked in orders, and
 * its orders and trades. An order with a trigger waits until [fireReached] finds that it can fill,
 * or until it is cancelled.
 */
internal class FakeBinanceSpot(exchange: FakeBinanceExchange) :
    FakeBinanceAccount(exchange, BinanceProduct.spot) {

  /** The account's balance of each asset, including what is locked in its orders. */
  val coins = sortedMapOf<String, BigDecimal>()

  /** The asset and amount that each open order has locked. */
  private val locks = mutableMapOf<FakeBinanceOrder, Pair<String, BigDecimal>>()

  override fun answer(request: Asked): JsonElement =
      when ("${request.method} ${request.path}") {
        "GET v3/account" -> account(omitZero = request.parameters["omitZeroBalances"] == "true")
        "GET v3/order" -> read(request.order() ?: refuse(-2013, "Order does not exist."))
        "GET v3/openOrders" -> request.openOrders().map { read(it) }.listed()
        "GET v3/allOrders" -> allOrders(request)
        "GET v3/myTrades" -> myTrades(request)
        "POST v3/order" -> place(request)
        "DELETE v3/order" -> {
          val order = request.order()?.takeIf { it.open } ?: refuse(-2011, "Unknown order sent.")
          cancel(order)
        }
        "DELETE v3/openOrders" -> {
          request.need("symbol")
          request
              .openOrders()
              .ifEmpty { refuse(-2011, "Unknown order sent.") }
              .map { cancel(it) }
              .listed()
        }
        else -> error("Spot has no ${request.method} ${request.path}")
      }

  private fun held(asset: String): BigDecimal = coins[asset] ?: BigDecimal.ZERO

  private fun locked(asset: String): BigDecimal =
      locks.values.filter { it.first == asset }.fold(BigDecimal.ZERO) { sum, it -> sum + it.second }

  private fun account(omitZero: Boolean): JsonObject =
      json(
          "canTrade" to true,
          "accountType" to "SPOT",
          "balances" to
              (coins.keys + listed.values.flatMap { listOf(it.baseAsset, it.quoteAsset) })
                  .distinct()
                  .filter { !omitZero || held(it).signum() != 0 }
                  .map { balance(it, "asset", "free", "locked") }
                  .listed(),
      )

  private fun balance(asset: String, named: String, free: String, locked: String): JsonObject =
      json(
          named to asset,
          free to (held(asset) - locked(asset)).written(),
          locked to locked(asset).written())

  private fun place(request: Asked): JsonObject {
    val symbol = request.tradingSymbol()
    val side = request.need("side")
    val type = request.need("type")
    val limited = type == "LIMIT" || type.endsWith("_LIMIT")
    val waits = type.startsWith("STOP_LOSS") || type.startsWith("TAKE_PROFIT")
    if (type !in symbol.orderTypes) refuse(-1116, "Invalid orderType.")
    if (limited) request.need("timeInForce") else request.refuseSent("timeInForce")
    val price =
        if (limited || type == "LIMIT_MAKER") request.needDecimal("price")
        else {
          request.refuseSent("price")
          BigDecimal.ZERO
        }
    val stopPrice =
        if (waits) request.needDecimal("stopPrice")
        else {
          request.refuseSent("stopPrice")
          BigDecimal.ZERO
        }
    val clientId = request.newClientId { refuse(-2010, "Duplicate order sent.") }
    val (bid, ask) = best(symbol.symbol)
    val touch = if (side == "BUY") ask else bid
    val quote =
        if (type == "MARKET" && "quoteOrderQty" in request.parameters) {
          request.refuseSent("quantity")
          request.needDecimal("quoteOrderQty")
        } else {
          request.refuseSent("quoteOrderQty")
          null
        }
    val step = filter(symbol, "LOT_SIZE", "stepSize")!!
    val quantity =
        quote?.divide(touch, 0 + step.scale(), RoundingMode.DOWN)?.let { it - it.remainder(step) }
            ?: request.needDecimal("quantity")
    requireFilters(symbol, side, type, price, stopPrice, quantity, touch, quote)

    val order =
        FakeBinanceOrder(
            id = nextOrderId(),
            clientId = clientId,
            symbol = symbol.symbol,
            side = side,
            type = type,
            timeInForce = request.parameters["timeInForce"] ?: "GTC",
            quantity = quantity,
            price = price,
            time = now(),
            stopPrice = stopPrice,
            quoteQuantity = quote ?: BigDecimal.ZERO,
        )
    if (waits && triggered(type, side, stopPrice, exchange.market.last(product, symbol.symbol)))
        refuse(-2010, "Order would trigger immediately.")
    val takes = type == "MARKET" || (!waits && if (order.buys) price >= ask else price <= bid)
    if (type == "LIMIT_MAKER" && takes) refuse(-2010, "Order would immediately match and take.")

    val at = if (type == "MARKET") touch else if (price.signum() > 0) price else stopPrice
    val lock = if (order.buys) symbol.quoteAsset to quantity * at else symbol.baseAsset to quantity
    if (held(lock.first) - locked(lock.first) < lock.second)
        refuse(-2010, "Account has insufficient balance for requested action.")
    orders += order
    report(order, "NEW")
    if (takes) fill(symbol, order, touch)
    else if (order.timeInForce != "GTC" && !waits) {
      order.status = "EXPIRED"
      report(order, "EXPIRED")
    } else {
      locks[order] = lock
      pushBalances(symbol)
    }
    return answered(order)
  }

  /** Fills each order whose trigger the last price has reached, if the order would then take. */
  fun fireReached() {
    for (order in locks.keys.filter { it.open && it.stopPrice.signum() > 0 }) {
      val last = exchange.market.last(product, order.symbol)
      if (!triggered(order.type, order.side, order.stopPrice, last)) continue
      val (bid, ask) = best(order.symbol)
      val takes =
          order.price.signum() == 0 || if (order.buys) order.price >= ask else order.price <= bid
      if (!takes) continue
      locks -= order
      fill(listed.getValue(order.symbol), order, if (order.buys) ask else bid)
    }
  }

  /**
   * Whether the last price has reached the trigger. Binance refuses a new order if it already has.
   */
  private fun triggered(type: String, side: String, stop: BigDecimal, last: BigDecimal): Boolean =
      if ((side == "BUY") == type.startsWith("STOP_LOSS")) last >= stop else last <= stop

  private fun requireFilters(
      symbol: BinanceSymbol,
      side: String,
      type: String,
      price: BigDecimal,
      stopPrice: BigDecimal,
      quantity: BigDecimal,
      touch: BigDecimal,
      quote: BigDecimal?,
  ) {
    fun broken(filter: String): Nothing = refuse(-1013, "Filter failure: $filter")
    val tick = filter(symbol, "PRICE_FILTER", "tickSize")!!
    for (given in listOf(price, stopPrice).filter { it.signum() > 0 }) {
      if (!given.isMultipleOf(tick) ||
          given < filter(symbol, "PRICE_FILTER", "minPrice")!! ||
          given > filter(symbol, "PRICE_FILTER", "maxPrice")!!)
          broken("PRICE_FILTER")
    }
    if (price.signum() > 0) {
      val (up, down) =
          if (side == "BUY") "bidMultiplierUp" to "bidMultiplierDown"
          else "askMultiplierUp" to "askMultiplierDown"
      val average = exchange.market.last(product, symbol.symbol)
      if (price > average * filter(symbol, "PERCENT_PRICE_BY_SIDE", up)!! ||
          price < average * filter(symbol, "PERCENT_PRICE_BY_SIDE", down)!!)
          broken("PERCENT_PRICE_BY_SIDE")
    }
    if (quantity < filter(symbol, "LOT_SIZE", "minQty")!! ||
        quantity > filter(symbol, "LOT_SIZE", "maxQty")!! ||
        !quantity.isMultipleOf(filter(symbol, "LOT_SIZE", "stepSize")!!))
        broken("LOT_SIZE")
    if (type == "MARKET" &&
        (quantity < filter(symbol, "MARKET_LOT_SIZE", "minQty")!! ||
            quantity > filter(symbol, "MARKET_LOT_SIZE", "maxQty")!!))
        broken("MARKET_LOT_SIZE")
    val at = if (price.signum() > 0) price else if (stopPrice.signum() > 0) stopPrice else touch
    if ((quote ?: (quantity * at)) < filter(symbol, "NOTIONAL", "minNotional")!!) broken("NOTIONAL")
  }

  /** Fills the whole order at [price]. The fee is 0.1 percent of what the order receives. */
  private fun fill(symbol: BinanceSymbol, order: FakeBinanceOrder, price: BigDecimal) {
    val quote = order.quantity * price
    val received = if (order.buys) order.quantity else quote
    val feeAsset = if (order.buys) symbol.baseAsset else symbol.quoteAsset
    val fee = received.multiply(FEE).setScale(8, RoundingMode.DOWN)
    val sign = if (order.buys) BigDecimal.ONE else BigDecimal.ONE.negate()
    coins[symbol.baseAsset] = held(symbol.baseAsset) + order.quantity * sign
    coins[symbol.quoteAsset] = held(symbol.quoteAsset) - quote * sign
    coins[feeAsset] = held(feeAsset) - fee
    order.executed = order.quantity
    order.other = quote
    order.averagePrice = price
    order.status = "FILLED"
    order.updated = now()
    val trade =
        FakeBinanceTrade(
            nextTradeId(),
            order,
            price,
            order.quantity,
            quote,
            fee,
            feeAsset,
            BigDecimal.ZERO,
            now())
    trades += trade
    report(order, "TRADE", trade)
    pushBalances(symbol)
  }

  private fun cancel(order: FakeBinanceOrder): JsonObject {
    order.status = "CANCELED"
    order.updated = now()
    locks -= order
    // The cancel has its own client order ID, and the order's ID is sent next to it.
    val cancelId = "cancel-${order.id}"
    report(order, "CANCELED", cancelId = cancelId)
    pushBalances(listed.getValue(order.symbol))
    return JsonObject(
        json("origClientOrderId" to order.clientId) +
            answered(order) +
            json("clientOrderId" to cancelId))
  }

  /**
   * The response to placing or cancelling an order. The only time in it is the time of the change.
   */
  private fun answered(order: FakeBinanceOrder): JsonObject =
      JsonObject(
          whole(order) - listOf("time", "updateTime", "isWorking") +
              json("transactTime" to order.updated))

  private fun read(order: FakeBinanceOrder): JsonObject = whole(order)

  private fun whole(order: FakeBinanceOrder): JsonObject =
      json(
          "symbol" to order.symbol,
          "orderId" to order.id,
          "orderListId" to -1,
          "clientOrderId" to order.clientId,
          "price" to order.price.written(),
          "origQty" to order.quantity.written(),
          "executedQty" to order.executed.written(),
          "origQuoteOrderQty" to order.quoteQuantity.written(),
          "cummulativeQuoteQty" to order.other.written(),
          "status" to order.status,
          "timeInForce" to order.timeInForce,
          "type" to order.type,
          "side" to order.side,
          "stopPrice" to order.stopPrice.written(),
          "icebergQty" to BigDecimal.ZERO.written(),
          "time" to order.time,
          "updateTime" to order.updated,
          "isWorking" to (order.stopPrice.signum() == 0),
          "workingTime" to if (order.stopPrice.signum() == 0) order.time else -1,
          "selfTradePreventionMode" to "EXPIRE_MAKER",
      )

  /**
   * The newest orders, sorted from the oldest. If the request has an order ID or a start time, it
   * returns the first orders from there instead.
   */
  private fun allOrders(request: Asked): JsonElement {
    val symbol = request.symbol().symbol
    val limit = request.limit(standard = 500, most = 1000)
    val (from, to) = request.day()
    val first = request.whole("orderId")
    val found =
        orders
            .filter { it.symbol == symbol && it.time in from..to && it.id >= (first ?: 0) }
            .sortedBy { it.id }
    return (if (first != null || "startTime" in request.parameters) found.take(limit)
        else found.takeLast(limit))
        .map { read(it) }
        .listed()
  }

  private fun myTrades(request: Asked): JsonElement {
    val symbol = request.symbol().symbol
    val limit = request.limit(standard = 500, most = 1000)
    val (from, to) = request.day()
    val order = request.whole("orderId")
    val first = request.whole("fromId")
    val found =
        trades.filter {
          it.order.symbol == symbol &&
              it.time in from..to &&
              (order == null || it.order.id == order) &&
              it.id >= (first ?: 0)
        }
    return (if (first != null || "startTime" in request.parameters) found.take(limit)
        else found.takeLast(limit))
        .map {
          json(
              "symbol" to symbol,
              "id" to it.id,
              "orderId" to it.order.id,
              "orderListId" to -1,
              "price" to it.price.written(),
              "qty" to it.quantity.written(),
              "quoteQty" to it.other.written(),
              "commission" to it.commission.written(),
              "commissionAsset" to it.commissionAsset,
              "time" to it.time,
              "isBuyer" to it.order.buys,
              "isMaker" to false,
              "isBestMatch" to true,
          )
        }
        .listed()
  }

  /** The time range of a history request. It can be at most a day if both ends are given. */
  private fun Asked.day(): Pair<Long, Long> {
    val from = whole("startTime")
    val to = whole("endTime")
    if (from != null && to != null && to - from > 24.hours.inWholeMilliseconds)
        refuse(-1127, "More than 24 hours between startTime and endTime.")
    return (from ?: 0) to (to ?: Long.MAX_VALUE)
  }

  private fun report(
      order: FakeBinanceOrder,
      execution: String,
      trade: FakeBinanceTrade? = null,
      cancelId: String? = null,
  ) {
    val zero = BigDecimal.ZERO.written()
    exchange.push(
        product,
        json(
            "subscriptionId" to 0,
            "event" to
                json(
                    "e" to "executionReport",
                    "E" to now(),
                    "s" to order.symbol,
                    "c" to (cancelId ?: order.clientId),
                    "S" to order.side,
                    "o" to order.type,
                    "f" to order.timeInForce,
                    "q" to order.quantity.written(),
                    "p" to order.price.written(),
                    "P" to order.stopPrice.written(),
                    "F" to zero,
                    "g" to -1,
                    "C" to if (cancelId != null) order.clientId else "",
                    "x" to execution,
                    "X" to order.status,
                    "r" to "NONE",
                    "i" to order.id,
                    "l" to (trade?.quantity?.written() ?: zero),
                    "z" to order.executed.written(),
                    "L" to (trade?.price?.written() ?: zero),
                    "n" to (trade?.commission?.written() ?: "0"),
                    "N" to trade?.commissionAsset,
                    "T" to order.updated,
                    "t" to (trade?.id ?: -1),
                    "w" to (order.open && order.stopPrice.signum() == 0),
                    "m" to false,
                    "M" to false,
                    "O" to order.time,
                    "Z" to order.other.written(),
                    "Y" to (trade?.other?.written() ?: zero),
                    "Q" to order.quoteQuantity.written(),
                    "V" to "EXPIRE_MAKER",
                )))
  }

  private fun pushBalances(symbol: BinanceSymbol) {
    exchange.push(
        product,
        json(
            "subscriptionId" to 0,
            "event" to
                json(
                    "e" to "outboundAccountPosition",
                    "E" to now(),
                    "u" to now(),
                    "B" to
                        listOf(symbol.baseAsset, symbol.quoteAsset)
                            .map { balance(it, "a", "f", "l") }
                            .listed(),
                )))
  }

  private companion object {
    val FEE = BigDecimal("0.001")
  }
}
