package io.plurex.sdk.provider.binance

import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.provider.binance.client.BinanceContractType
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import io.plurex.sdk.provider.binance.client.BinanceSymbolStatus
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.time.Duration.Companion.days
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The USDⓈ-M or COIN-M account of the in-memory Binance. It has a wallet for each margin asset, a
 * leverage for each symbol, and its positions, orders, trades and income. All positions use cross
 * margin. There is no funding and no liquidation.
 *
 * Its algo service holds the orders with a trigger, and numbers them separately. When the trigger
 * is reached, the order becomes `TRIGGERING`. It then becomes `TRIGGERED` if the matching engine
 * accepts a new order for it, or `REJECTED` if not. It becomes `FINISHED` when that new order has
 * closed.
 */
internal class FakeBinanceFutures(exchange: FakeBinanceExchange, product: BinanceProduct) :
    FakeBinanceAccount(exchange, product) {
  private val inverse = product == BinanceProduct.coinm

  /** One side of a position. [size] is negative for a short position. */
  private class Position(var size: BigDecimal, var entry: BigDecimal)

  private class Income(
      val type: String,
      val number: Long,
      val asset: String,
      val amount: BigDecimal,
      val info: String,
      val time: Long,
      val trade: FakeBinanceTrade?,
  )

  val wallets = sortedMapOf<String, BigDecimal>()

  /** The leverage of each symbol. It is 20 until it is set. */
  val leverages = mutableMapOf<String, Int>()
  private val positions = mutableMapOf<Pair<String, String>, Position>()
  private val income = mutableListOf<Income>()

  val algoOrders = mutableListOf<FakeBinanceAlgoOrder>()
  private var algoIds = 2_000_000L

  /** Whether the account has no open position. */
  fun flat(): Boolean = positions.values.all { it.size.signum() == 0 }

  /** Adds [amount] of [asset] to the wallet, as a transfer from the spot account does. */
  fun transfer(asset: String, amount: BigDecimal) = post("TRANSFER", asset, amount, null)

  /**
   * The most that an order can trade when it is placed, or null for no limit. The rest of a market
   * order or an immediate or cancel order then expires. The rest of any other order stays in the
   * book.
   */
  var depth: BigDecimal? = null

  /** Trades [size] of a resting [order] at the order's own price. */
  fun trade(order: FakeBinanceOrder, size: BigDecimal) {
    fill(listed.getValue(order.symbol), order, order.price, size)
    finishWhatBecame(order)
  }

  /** Triggers each algo order whose trigger price has been reached. */
  fun fireReached() =
      algoOrders.filter { it.waits && it.reachedAt(workingPrice(it)) }.forEach { fire(it) }

  override fun answer(request: Asked): JsonElement {
    val account = if (inverse) "v1" else "v3"
    return when ("${request.method} ${request.path}") {
      "GET $account/balance" -> assets().map { balance(it) }.listed()
      "GET $account/account" -> account()
      "GET $account/positionRisk" -> positionRisk(request)
      "GET v1/positionSide/dual" -> json("dualSidePosition" to exchange.hedged)
      "POST v1/positionSide/dual" -> setHedged(request.need("dualSidePosition") == "true")
      "POST v1/leverage" -> setLeverage(request)
      "GET ${if (inverse) "v2" else "v1"}/leverageBracket" -> leverageBrackets()
      "GET v1/order" ->
          read(request.order()?.takeIf { kept(it) } ?: refuse(-2013, "Order does not exist."))
      "GET v1/openOrders" -> request.openOrders().map { read(it) }.listed()
      "GET v1/allOrders" -> allOrders(request)
      "GET v1/userTrades" -> userTrades(request)
      "GET v1/income" -> income(request)
      "POST v1/order" -> place(request)
      "DELETE v1/order" ->
          cancel(request.order()?.takeIf { it.open } ?: refuse(-2011, "Unknown order sent."))
      "DELETE v1/allOpenOrders" -> {
        request.need("symbol")
        request.openOrders().forEach { cancel(it) }
        json("code" to 200, "msg" to "The operation of cancel all open order is done.")
      }
      "POST v1/algoOrder" -> placeAlgo(request)
      "GET v1/algoOrder" -> {
        if (exchange.algoReadsThatMiss > 0) {
          exchange.algoReadsThatMiss--
          refuse(-2013, "Order does not exist.")
        }
        val algo =
            request.algoOrder()?.takeIf { kept(it) } ?: refuse(-2013, "Order does not exist.")
        JsonObject(
            read(algo) +
                json(
                    "actualType" to algo.asks.type,
                    // Binance's own example has the order's size here, even though that order never
                    // triggered.
                    "actualQty" to algo.asks.quantity.toPlainString()))
      }
      "DELETE v1/algoOrder" -> {
        val algo = request.algoOrder()?.takeIf { it.waits } ?: refuse(-2011, "Unknown order sent.")
        cancelAlgo(algo)
        json(
            "algoId" to algo.id,
            "clientAlgoId" to algo.clientId,
            "code" to "200",
            "msg" to "success")
      }
      "GET v1/openAlgoOrders" -> request.openAlgoOrders().map { read(it) }.listed()
      "GET v1/allAlgoOrders" -> allAlgoOrders(request)
      "DELETE v1/algoOpenOrders" -> {
        request.need("symbol")
        request.openAlgoOrders().filter { it.waits }.forEach { cancelAlgo(it) }
        json("code" to 200, "msg" to "The operation of cancel all open order is done.")
      }
      else -> usdmAlone(request)
    }
  }

  private fun usdmAlone(request: Asked): JsonElement =
      when ("${request.method} ${request.path}".takeIf { !inverse }) {
        "GET v1/multiAssetsMargin" -> json("multiAssetsMargin" to false)
        "GET v1/symbolConfig" -> {
          val asked =
              if ("symbol" in request.parameters) listOf(request.symbol()) else listed.values
          asked
              .map {
                json(
                    "symbol" to it.symbol,
                    "marginType" to "CROSSED",
                    "isAutoAddMargin" to false,
                    "leverage" to leverage(it),
                    "maxNotionalValue" to "1000000",
                )
              }
              .listed()
        }
        else -> error("$product has no ${request.method} ${request.path}")
      }

  /**
   * Sets the position mode, which both futures accounts share. It can change only while neither has
   * an open order or a position.
   */
  private fun setHedged(hedged: Boolean): JsonObject {
    if (hedged == exchange.hedged) refuse(-4059, "No need to change position side.")
    if (exchange.futures.any { futures -> futures.orders.any { it.open } })
        refuse(-4067, "Position side cannot be changed if there exists open orders.")
    if (exchange.futures.any { !it.flat() })
        refuse(-4068, "Position side cannot be changed if there exists position.")
    exchange.hedged = hedged
    return json("code" to 200, "msg" to "success")
  }

  private fun setLeverage(request: Asked): JsonObject {
    val symbol = request.symbol()
    val leverage = request.need("leverage").whole("leverage").toInt()
    if (leverage !in 1..maximumLeverage(symbol)) refuse(-4028, "Leverage $leverage is not valid")
    leverages[symbol.symbol] = leverage
    return json(
        "leverage" to leverage,
        (if (inverse) "maxQty" else "maxNotionalValue") to "1000",
        "symbol" to symbol.symbol)
  }

  private fun leverage(symbol: BinanceSymbol): Int = leverages[symbol.symbol] ?: 20

  /** The maximum leverage of each symbol, which is higher for Bitcoin than for the others. */
  private fun maximumLeverage(symbol: BinanceSymbol): Int =
      when {
        symbol.baseAsset != "BTC" -> 75
        inverse -> 125
        else -> 150
      }

  /** Two brackets for each symbol. The first has the symbol's maximum leverage. */
  private fun leverageBrackets(): JsonElement =
      listed.values
          .map { symbol ->
            val most = maximumLeverage(symbol)
            json(
                "symbol" to symbol.symbol,
                "brackets" to
                    listOf(most, most / 2)
                        .mapIndexed { at, leverage ->
                          json("bracket" to at + 1, "initialLeverage" to leverage)
                        }
                        .listed())
          }
          .listed()

  private fun assets(): Set<String> =
      if (inverse) wallets.keys + listed.values.mapNotNull { it.marginAsset } else wallets.keys

  private fun wallet(asset: String): BigDecimal = wallets[asset] ?: BigDecimal.ZERO

  private fun mark(symbol: BinanceSymbol): BigDecimal = exchange.market.mark(product, symbol.symbol)

  /** The value of [size] of a symbol at [price], in the symbol's margin asset. */
  private fun worth(symbol: BinanceSymbol, size: BigDecimal, price: BigDecimal): BigDecimal =
      if (inverse) size.multiply(symbol.contractSize).divide(price, MathContext.DECIMAL64)
      else size * price

  /**
   * The profit of a position of [size], opened at [entry], when the price is [price]. It is in the
   * margin asset.
   */
  private fun profit(
      symbol: BinanceSymbol,
      size: BigDecimal,
      entry: BigDecimal,
      price: BigDecimal,
  ): BigDecimal =
      if (size.signum() == 0) BigDecimal.ZERO
      else if (inverse) worth(symbol, size, entry) - worth(symbol, size, price)
      else worth(symbol, size, price) - worth(symbol, size, entry)

  private fun held(asset: String): List<Pair<BinanceSymbol, Position>> =
      positions
          .map { (key, position) -> listed.getValue(key.first) to position }
          .filter { (symbol, _) -> symbol.marginAsset == asset }

  private fun unrealized(asset: String): BigDecimal =
      held(asset).fold(BigDecimal.ZERO) { sum, (symbol, position) ->
        sum + profit(symbol, position.size, position.entry, mark(symbol))
      }

  private fun positionValue(asset: String, share: (BinanceSymbol) -> BigDecimal): BigDecimal =
      held(asset).fold(BigDecimal.ZERO) { sum, (symbol, position) ->
        sum + worth(symbol, position.size.abs(), mark(symbol)) * share(symbol)
      }

  private fun positionMargin(asset: String): BigDecimal =
      positionValue(asset) {
        BigDecimal.ONE.divide(BigDecimal(leverage(it)), MathContext.DECIMAL64)
      }

  private fun orderMargin(asset: String): BigDecimal =
      orders
          .filter { it.open && listed.getValue(it.symbol).marginAsset == asset && !reduces(it) }
          .fold(BigDecimal.ZERO) { sum, order ->
            sum + margin(listed.getValue(order.symbol), order.remaining, order.price)
          }

  private fun margin(symbol: BinanceSymbol, size: BigDecimal, price: BigDecimal): BigDecimal =
      worth(symbol, size, price).divide(BigDecimal(leverage(symbol)), MathContext.DECIMAL64)

  private fun available(asset: String): BigDecimal =
      (wallet(asset) + unrealized(asset) - positionMargin(asset) - orderMargin(asset)).max(
          BigDecimal.ZERO)

  private fun balance(asset: String): JsonObject =
      json(
          "accountAlias" to "fake",
          "asset" to asset,
          "balance" to wallet(asset).written(),
          "crossWalletBalance" to wallet(asset).written(),
          "crossUnPnl" to unrealized(asset).written(),
          "availableBalance" to available(asset).written(),
          "updateTime" to now(),
      )

  private fun account(): JsonObject {
    val assets =
        assets().map { asset ->
          val margin = positionMargin(asset) + orderMargin(asset)
          json(
              "asset" to asset,
              "walletBalance" to wallet(asset).written(),
              "unrealizedProfit" to unrealized(asset).written(),
              "marginBalance" to (wallet(asset) + unrealized(asset)).written(),
              "maintMargin" to positionValue(asset) { MAINTENANCE }.written(),
              "initialMargin" to margin.written(),
              "positionInitialMargin" to positionMargin(asset).written(),
              "openOrderInitialMargin" to orderMargin(asset).written(),
              "crossWalletBalance" to wallet(asset).written(),
              "crossUnPnl" to unrealized(asset).written(),
              "availableBalance" to available(asset).written(),
              "updateTime" to now(),
          )
        }
    return json("assets" to assets.listed())
  }

  /**
   * USDⓈ-M returns the symbols that have a position or an open order. COIN-M returns every contract
   * of the `pair` that is trading. For a hedged account, USDⓈ-M returns two rows for each symbol.
   * COIN-M returns three, and the row for both sides is empty.
   */
  private fun positionRisk(request: Asked): JsonElement {
    val asked =
        if (inverse)
            listed.values.filter {
              it.state == BinanceSymbolStatus.TRADING &&
                  it.pair == (request.parameters["pair"] ?: it.pair)
            }
        else {
          val symbol = if ("symbol" in request.parameters) request.symbol() else null
          listed.values.filter { listed ->
            (symbol == null || listed == symbol) &&
                (orders.any { it.open && it.symbol == listed.symbol } ||
                    positions.any { (key, held) ->
                      key.first == listed.symbol && held.size.signum() != 0
                    })
          }
        }
    val sides =
        when {
          !exchange.hedged -> listOf("BOTH")
          inverse -> listOf("LONG", "SHORT", "BOTH")
          else -> listOf("LONG", "SHORT")
        }
    return asked.flatMap { symbol -> sides.map { positionRow(symbol, it) } }.listed()
  }

  private fun positionRow(symbol: BinanceSymbol, side: String): JsonObject {
    val position = positions[symbol.symbol to side]
    val size = position?.size ?: BigDecimal.ZERO
    val entry = if (size.signum() == 0) BigDecimal.ZERO else position!!.entry
    val row =
        json(
            "symbol" to symbol.symbol,
            "positionSide" to side,
            "positionAmt" to size.toPlainString(),
            "entryPrice" to entry.written(),
            "breakEvenPrice" to entry.written(),
            "markPrice" to mark(symbol).written(),
            "unRealizedProfit" to profit(symbol, size, entry, mark(symbol)).written(),
            "liquidationPrice" to "0",
            "updateTime" to now(),
        )
    return JsonObject(
        row +
            if (inverse)
                json(
                    "leverage" to leverage(symbol).toString(),
                    "maxQty" to "50",
                    "marginType" to "cross")
            else json("marginAsset" to symbol.marginAsset, "isolatedMargin" to "0", "adl" to 0))
  }

  private fun place(request: Asked): JsonObject {
    val symbol = request.tradingSymbol()
    if (symbol.contractType !in BinanceContractType.PERPETUALS) refuse(-1121, "Invalid symbol.")
    val side = request.need("side")
    val type = request.need("type")
    if (type != "LIMIT" && type != "MARKET")
        refuse(
            -4120,
            "Order type not supported for this endpoint. Please use the Algo Order API endpoints " +
                "instead.")
    val limited = type == "LIMIT"
    val timeInForce = if (limited) request.need("timeInForce") else "GTC"
    val clientId = request.newClientId { refuse(-4116, "ClientOrderId is duplicated.") }
    val order = request.order(symbol, side, type, timeInForce, nextOrderId(), clientId)
    requireFilters(symbol, order)
    enter(symbol, order)
    return answered(order)
  }

  /**
   * Builds the order that a request describes, for the matching engine or for the algo service.
   */
  private fun Asked.order(
      symbol: BinanceSymbol,
      side: String,
      type: String,
      timeInForce: String,
      id: Long,
      clientId: String,
  ): FakeBinanceOrder {
    val limited = type == "LIMIT"
    val price = if (limited) needDecimal("price") else BigDecimal.ZERO
    if (!limited) {
      refuseSent("price")
      refuseSent("timeInForce")
    }
    val quantity = needDecimal("quantity")
    val positionSide = parameters["positionSide"] ?: "BOTH"
    if (exchange.hedged != (positionSide != "BOTH"))
        refuse(-4061, "Order's position side does not match user's setting.")
    if (exchange.hedged) refuseSent("reduceOnly")
    return FakeBinanceOrder(
        id = id,
        clientId = clientId,
        symbol = symbol.symbol,
        side = side,
        type = type,
        timeInForce = timeInForce,
        quantity = quantity,
        price = price,
        time = now(),
        positionSide = positionSide,
        reduceOnly = parameters["reduceOnly"] == "true",
    )
  }

  /**
   * Places [order] in the matching engine, or refuses it. If it is accepted, [taken] is called
   * before the order is reported.
   */
  private fun enter(symbol: BinanceSymbol, order: FakeBinanceOrder, taken: () -> Unit = {}) {
    val limited = order.type == "LIMIT"
    val timeInForce = order.timeInForce
    val price = order.price
    val (bid, ask) = best(symbol.symbol)
    val touch = if (order.buys) ask else bid
    val takes = !limited || if (order.buys) price >= ask else price <= bid
    requireRoom(symbol, order, if (limited) price else touch)

    // USDⓈ-M refuses a post only order that would take and a fill or kill order that cannot fill,
    // and keeps no record of them. COIN-M documents no such refusal, so there the order expires.
    val finds = depth?.min(order.quantity) ?: order.quantity
    val fails =
        if (timeInForce == "GTX") takes
        else timeInForce == "FOK" && (!takes || finds < order.quantity)
    if (fails && !inverse) {
      if (timeInForce == "GTX")
          refuse(
              -5022,
              "Due to the order could not be executed as maker, the Post Only order will be " +
                  "rejected. The order will not be recorded in the order history")
      refuse(
          -5021,
          "Due to the order could not be filled immediately, the FOK order has been rejected. " +
              "The order will not be recorded in the order history")
    }
    orders += order
    taken()
    report(order, "NEW")
    if (fails || (timeInForce == "IOC" && !takes)) {
      order.status = "EXPIRED"
      report(order, "EXPIRED")
    } else if (takes) {
      fill(symbol, order, touch, finds)
      if (order.open && (!limited || timeInForce == "IOC")) {
        order.status = "EXPIRED"
        report(order, "EXPIRED")
      }
    }
  }

  private fun placeAlgo(request: Asked): JsonObject {
    if (request.need("algoType") != "CONDITIONAL")
        refuse(-1130, "Data sent for parameter 'algoType' is not valid.")
    val symbol = request.tradingSymbol()
    if (symbol.contractType !in BinanceContractType.PERPETUALS) refuse(-1121, "Invalid symbol.")
    val type = request.need("type")
    if (type !in CONDITIONAL_TYPES) refuse(-1116, "Invalid orderType.")
    val limited = type == "STOP" || type == "TAKE_PROFIT"
    val clientId = request.clientId("clientAlgoId")
    if (algoOrders.any { it.waits && it.clientId == clientId })
        refuse(-4116, "ClientOrderId is duplicated.")
    val asks =
        request.order(
            symbol,
            request.need("side"),
            if (limited) "LIMIT" else "MARKET",
            if (limited) request.parameters["timeInForce"] ?: "GTC" else "GTC",
            id = 0,
            clientId = "")
    requireFilters(symbol, asks)
    val trigger = request.needDecimal("triggerPrice")
    if (!trigger.isMultipleOf(filter(symbol, "PRICE_FILTER", "tickSize")!!))
        refuse(-4014, "Price not increased by tick size.")
    val algo =
        FakeBinanceAlgoOrder(
            id = ++algoIds,
            clientId = clientId,
            asks = asks,
            type = type,
            triggerPrice = trigger,
            workingType = request.parameters["workingType"] ?: "CONTRACT_PRICE")
    if (algo.reachedAt(workingPrice(algo))) refuse(-2021, "Order would immediately trigger.")
    algoOrders += algo
    reportAlgo(algo)
    return JsonObject(read(algo) - listOf("actualOrderId", "actualPrice"))
  }

  private fun workingPrice(algo: FakeBinanceAlgoOrder): BigDecimal =
      if (algo.workingType == "MARK_PRICE") exchange.market.mark(product, algo.asks.symbol)
      else exchange.market.last(product, algo.asks.symbol)

  /**
   * Triggers an algo order. The new order has the same client order ID as the algo order, as on
   * Demo Trading.
   */
  private fun fire(algo: FakeBinanceAlgoOrder) {
    fun become(status: String) {
      algo.status = status
      algo.updated = now()
      reportAlgo(algo)
    }
    if (algo.waits) {
      algo.triggered = now()
      become("TRIGGERING")
      if (exchange.holdsFiring) return
    }
    val id = nextOrderId()
    val order =
        FakeBinanceOrder(
            id = id,
            clientId = algo.clientId,
            symbol = algo.asks.symbol,
            side = algo.asks.side,
            type = algo.asks.type,
            timeInForce = algo.asks.timeInForce,
            quantity = algo.asks.quantity,
            price = algo.asks.price,
            time = now(),
            positionSide = algo.asks.positionSide,
            reduceOnly = algo.asks.reduceOnly,
            algoId = algo.id,
        )
    try {
      enter(listed.getValue(order.symbol), order) {
        algo.became = order
        if (exchange.algoServiceFirst) become("TRIGGERED")
      }
    } catch (e: ExecutionHostException) {
      algo.failure = e.error.nativeDescription.orEmpty()
      become("REJECTED")
      return
    }
    if (!exchange.algoServiceFirst) become("TRIGGERED")
    if (!order.open) become("FINISHED")
  }

  /**
   * Places the matching engine order of each algo order that has triggered but has not become an
   * order yet.
   */
  fun placeFiring() = algoOrders.filter { it.status == "TRIGGERING" }.forEach { fire(it) }

  private fun cancelAlgo(algo: FakeBinanceAlgoOrder) {
    algo.status = "CANCELED"
    algo.updated = now()
    reportAlgo(algo)
  }

  /**
   * The algo order in a request, found by either ID. Binance does not ask for a symbol here, so
   * none is checked.
   */
  private fun Asked.algoOrder(): FakeBinanceAlgoOrder? {
    val id = parameters["algoId"]
    val clientId = parameters["clientAlgoId"]
    if (id == null && clientId == null)
        refuse(-1102, "Param 'algoId' or 'clientAlgoId' must be sent, but both were empty/null!")
    return algoOrders.lastOrNull {
      if (id != null) it.id == id.whole("algoId") else it.clientId == clientId
    }
  }

  private fun Asked.openAlgoOrders(): List<FakeBinanceAlgoOrder> {
    val symbol = if ("symbol" in parameters) symbol().symbol else null
    return algoOrders.filter {
      (it.waits ||
          (exchange.listsFiredAsOpen && (it.status == "TRIGGERING" || it.became?.open == true))) &&
          (symbol == null || it.asks.symbol == symbol)
    }
  }

  private fun allAlgoOrders(request: Asked): JsonElement {
    val symbol = request.symbol().symbol
    val limit = request.limit(standard = 500, most = 1000)
    val (from, to) = request.week()
    if (to - from >= WEEK) refuse(-4165, "Invalid time interval")
    return algoOrders
        .filter { it.asks.symbol == symbol && it.asks.time in from..to && kept(it) }
        .take(limit)
        .map { read(it) }
        .listed()
  }

  /**
   * Whether Binance still returns an algo order. It does so for ninety days, or for three days if
   * the order closed without trading.
   */
  private fun kept(algo: FakeBinanceAlgoOrder): Boolean {
    val age = now() - algo.asks.time
    val untraded = algo.status in listOf("CANCELED", "EXPIRED") && algo.became == null
    return age <= 90.days.inWholeMilliseconds && !(untraded && age > 3.days.inWholeMilliseconds)
  }

  private fun read(algo: FakeBinanceAlgoOrder): JsonObject =
      json(
          "algoId" to algo.id,
          "clientAlgoId" to algo.clientId,
          "algoType" to "CONDITIONAL",
          "orderType" to algo.type,
          "symbol" to algo.asks.symbol,
          "side" to algo.asks.side,
          "positionSide" to algo.asks.positionSide,
          "timeInForce" to algo.asks.timeInForce,
          "quantity" to algo.asks.quantity.toPlainString(),
          "algoStatus" to algo.status,
          "actualOrderId" to algo.became?.id?.toString().orEmpty(),
          "actualPrice" to (algo.became?.averagePrice ?: BigDecimal.ZERO).written(),
          "triggerPrice" to algo.triggerPrice.toPlainString(),
          "price" to algo.asks.price.toPlainString(),
          "icebergQuantity" to null,
          "selfTradePreventionMode" to "EXPIRE_MAKER",
          "workingType" to algo.workingType,
          "priceMatch" to "NONE",
          "closePosition" to false,
          "priceProtect" to false,
          "reduceOnly" to algo.asks.reduceOnly,
          "createTime" to algo.asks.time,
          "updateTime" to algo.updated,
          "triggerTime" to algo.triggered,
          "goodTillDate" to 0,
      )

  private fun requireFilters(symbol: BinanceSymbol, order: FakeBinanceOrder) {
    val lot = if (order.type == "MARKET") "MARKET_LOT_SIZE" else "LOT_SIZE"
    if (order.quantity.signum() == 0) refuse(-4003, "Quantity less than or equal to zero.")
    if (order.quantity.stripTrailingZeros().scale() >
        filter(symbol, lot, "stepSize")!!.stripTrailingZeros().scale().coerceAtLeast(0))
        refuse(-1111, "Precision is over the maximum defined for this asset.")
    if (!order.quantity.isMultipleOf(filter(symbol, lot, "stepSize")!!))
        refuse(-4023, "Qty not increased by step size.")
    if (order.quantity < filter(symbol, lot, "minQty")!!)
        refuse(-4004, "Quantity less than min quantity.")
    if (order.quantity > filter(symbol, lot, "maxQty")!!)
        refuse(-4005, "Quantity greater than max quantity.")
    val mark = mark(symbol)
    if (order.type == "LIMIT") {
      if (!order.price.isMultipleOf(filter(symbol, "PRICE_FILTER", "tickSize")!!))
          refuse(-4014, "Price not increased by tick size.")
      if (order.price < filter(symbol, "PRICE_FILTER", "minPrice")!!)
          refuse(-4013, "Price less than min price.")
      val most = mark * filter(symbol, "PERCENT_PRICE", "multiplierUp")!!
      val least = mark * filter(symbol, "PERCENT_PRICE", "multiplierDown")!!
      if (order.buys && order.price > most)
          refuse(-4016, "Limit price can't be higher than ${most.toPlainString()}.")
      if (!order.buys && order.price < least)
          refuse(-4024, "Limit price can't be lower than ${least.toPlainString()}.")
    }
    val least = filter(symbol, "MIN_NOTIONAL", "notional") ?: return
    val value = order.quantity * if (order.type == "LIMIT") order.price else mark
    if (value < least && !reduces(order))
        refuse(
            -4164,
            "Order's notional must be no smaller than ${least.toPlainString()} (unless you choose " +
                "reduce only).")
  }

  /** Whether an order can only reduce a position. */
  private fun reduces(order: FakeBinanceOrder): Boolean =
      when (order.positionSide) {
        "LONG" -> !order.buys
        "SHORT" -> order.buys
        else -> order.reduceOnly
      }

  /**
   * Checks that an order can be accepted. An order that reduces needs a position to reduce, and any
   * other order needs enough margin.
   */
  private fun requireRoom(symbol: BinanceSymbol, order: FakeBinanceOrder, price: BigDecimal) {
    val size = positions[order.symbol to order.positionSide]?.size ?: BigDecimal.ZERO
    val closing = if ((size.signum() > 0) != order.buys) size.abs() else BigDecimal.ZERO
    if (reduces(order)) {
      if (closing < order.quantity) refuse(-2022, "ReduceOnly Order is rejected.")
      return
    }
    val opened = (order.quantity - closing).max(BigDecimal.ZERO)
    if (margin(symbol, opened, price) > available(symbol.marginAsset!!))
        refuse(-2019, "Margin is insufficient.")
  }

  /** Trades [size] of the order at [price]. The fee is 0.05 percent of the value. */
  private fun fill(
      symbol: BinanceSymbol,
      order: FakeBinanceOrder,
      price: BigDecimal,
      size: BigDecimal,
  ) {
    val asset = symbol.marginAsset!!
    val position =
        positions.getOrPut(order.symbol to order.positionSide) {
          Position(BigDecimal.ZERO, BigDecimal.ZERO)
        }
    val change = if (order.buys) size else size.negate()
    val before = position.size
    var realized = BigDecimal.ZERO
    if (before.signum() == 0 || before.signum() == change.signum()) {
      position.entry = averageEntry(symbol, before.abs(), position.entry, size, price)
    } else {
      val closed = before.abs().min(size) * BigDecimal(before.signum())
      realized = profit(symbol, closed, position.entry, price).setScale(8, RoundingMode.HALF_UP)
      if (size > before.abs()) position.entry = price
    }
    position.size = before + change
    val value = worth(symbol, size, price)
    val fee = value.multiply(FEE).setScale(8, RoundingMode.DOWN)
    order.averagePrice = averageEntry(symbol, order.executed, order.averagePrice, size, price)
    order.executed += size
    order.other += value
    order.status = if (order.remaining.signum() == 0) "FILLED" else "PARTIALLY_FILLED"
    // The order's last change has the same time as the trade.
    val at = now()
    order.updated = at
    val trade = FakeBinanceTrade(nextTradeId(), order, price, size, value, fee, asset, realized, at)
    trades += trade
    post("COMMISSION", asset, fee.negate(), trade)
    if (realized.signum() != 0) post("REALIZED_PNL", asset, realized, trade)
    exchange.push(product, accountUpdate(symbol, order.positionSide, position))
    report(order, "TRADE", trade)
  }

  /** The average entry price of a position after adding to it. */
  private fun averageEntry(
      symbol: BinanceSymbol,
      held: BigDecimal,
      entry: BigDecimal,
      added: BigDecimal,
      price: BigDecimal,
  ): BigDecimal {
    if (held.signum() == 0) return price
    val whole = worth(symbol, held, entry) + worth(symbol, added, price)
    return if (inverse)
        (held + added).multiply(symbol.contractSize).divide(whole, 8, RoundingMode.HALF_UP)
    else whole.divide(held + added, 8, RoundingMode.HALF_UP)
  }

  /** Adds a row of income. Binance numbers the rows of each income type separately. */
  private fun post(type: String, asset: String, amount: BigDecimal, trade: FakeBinanceTrade?) {
    wallets[asset] = wallet(asset) + amount
    val number = income.count { it.type == type } + 1L
    income += Income(type, number, asset, amount, trade?.id?.toString() ?: "TRANSFER", now(), trade)
  }

  private fun cancel(order: FakeBinanceOrder): JsonObject {
    order.status = "CANCELED"
    order.updated = now()
    report(order, "CANCELED")
    finishWhatBecame(order)
    return answered(order)
  }

  /** Marks an algo order as finished when the order it became closes. */
  private fun finishWhatBecame(order: FakeBinanceOrder) {
    if (order.open) return
    val algo = algoOrders.find { it.became === order } ?: return
    algo.status = "FINISHED"
    algo.updated = now()
    reportAlgo(algo)
  }

  /**
   * The response to placing or cancelling an order. It has no creation time and no average price.
   */
  private fun answered(order: FakeBinanceOrder): JsonObject =
      JsonObject(
          read(order) - listOf("time", "avgPrice", "cumQuote", "cumBase") +
              json("cumQty" to order.executed.toPlainString()))

  private fun read(order: FakeBinanceOrder): JsonObject =
      json(
          "symbol" to order.symbol,
          "pair" to listed.getValue(order.symbol).pair,
          "orderId" to order.id,
          "clientOrderId" to order.clientId,
          "avgPrice" to order.averagePrice.toPlainString(),
          "price" to order.price.toPlainString(),
          "origQty" to order.quantity.toPlainString(),
          "executedQty" to order.executed.toPlainString(),
          (if (inverse) "cumBase" else "cumQuote") to order.other.written(),
          "status" to order.status,
          "timeInForce" to order.timeInForce,
          "type" to order.type,
          "origType" to order.type,
          "side" to order.side,
          "positionSide" to order.positionSide,
          "reduceOnly" to order.reduceOnly,
          "closePosition" to false,
          "stopPrice" to "0",
          "workingType" to "CONTRACT_PRICE",
          "priceProtect" to false,
          "priceMatch" to "NONE",
          "selfTradePreventionMode" to "EXPIRE_MAKER",
          "time" to order.time,
          "updateTime" to order.updated,
      )

  /**
   * Whether Binance still returns an order. It does so for ninety days, or for three days if the
   * order closed without trading.
   */
  private fun kept(order: FakeBinanceOrder): Boolean {
    val age = now() - order.time
    val untraded = !order.open && order.executed.signum() == 0
    return age <= 90.days.inWholeMilliseconds && !(untraded && age > 3.days.inWholeMilliseconds)
  }

  private fun allOrders(request: Asked): JsonElement {
    val symbol = request.symbol().symbol
    val limit =
        if (inverse) request.limit(standard = 50, most = 100)
        else request.limit(standard = 500, most = 1000)
    val (from, to) = request.week()
    if (to - from >= WEEK) refuse(-4165, "Invalid time interval")
    return orders
        .filter { it.symbol == symbol && it.time in from..to && kept(it) }
        .take(limit)
        .map { read(it) }
        .listed()
  }

  private fun userTrades(request: Asked): JsonElement {
    val symbol = request.symbol().symbol
    val limit = request.limit(standard = if (inverse) 50 else 500, most = 1000)
    val order = request.whole("orderId")
    val first = request.whole("fromId")
    if (first != null) {
      request.refuseSent("startTime")
      request.refuseSent("endTime")
    }
    val (from, to) = request.week()
    if (to - from > WEEK) refuse(-4165, "Invalid time interval")
    return trades
        .filter {
          it.order.symbol == symbol &&
              it.time in from..to &&
              now() - it.time <= 90.days.inWholeMilliseconds &&
              (order == null || it.order.id == order) &&
              it.id >= (first ?: 0)
        }
        .take(limit)
        .map {
          json(
              "symbol" to symbol,
              "pair" to listed.getValue(symbol).pair,
              "id" to it.id,
              "orderId" to it.order.id,
              "side" to it.order.side,
              "price" to it.price.toPlainString(),
              "qty" to it.quantity.toPlainString(),
              "quoteQty" to if (inverse) "0" else it.other.written(),
              "baseQty" to if (inverse) it.other.written() else "0",
              "realizedPnl" to it.realized.written(),
              "marginAsset" to it.commissionAsset,
              "commission" to it.commission.written(),
              "commissionAsset" to it.commissionAsset,
              "time" to it.time,
              "positionSide" to it.order.positionSide,
              "buyer" to it.order.buys,
              "maker" to false,
          )
        }
        .listed()
  }

  private fun income(request: Asked): JsonElement {
    val limit = request.limit(standard = 100, most = 1000)
    val (from, to) = request.week()
    return income
        .filter { it.time in from..to && now() - it.time <= 90.days.inWholeMilliseconds }
        .take(limit)
        .map {
          json(
              "symbol" to it.trade?.order?.symbol.orEmpty(),
              "incomeType" to it.type,
              "income" to it.amount.written(),
              "asset" to it.asset,
              "info" to it.info,
              "time" to it.time,
              // USDⓈ-M sends this as a number, and COIN-M sends it as a string.
              "tranId" to if (inverse) it.number.toString() else it.number,
              "tradeId" to it.trade?.id?.toString().orEmpty(),
          )
        }
        .listed()
  }

  /** The time range of a history request. The default is the last seven days. */
  private fun Asked.week(): Pair<Long, Long> {
    val to = whole("endTime") ?: now()
    return (whole("startTime") ?: (to - WEEK + 1)) to to
  }

  private fun accountUpdate(symbol: BinanceSymbol, side: String, position: Position): JsonObject =
      json(
          "e" to "ACCOUNT_UPDATE",
          "E" to now(),
          "T" to now(),
          "a" to
              json(
                  "m" to "ORDER",
                  "B" to
                      listOf(
                              json(
                                  "a" to symbol.marginAsset,
                                  "wb" to wallet(symbol.marginAsset!!).written(),
                                  "cw" to wallet(symbol.marginAsset).written(),
                                  "bc" to "0"))
                          .listed(),
                  "P" to
                      listOf(
                              json(
                                  "s" to symbol.symbol,
                                  "pa" to position.size.toPlainString(),
                                  "ep" to position.entry.written(),
                                  "mt" to "cross",
                                  "ps" to side))
                          .listed(),
              ))

  private fun report(order: FakeBinanceOrder, execution: String, trade: FakeBinanceTrade? = null) {
    val fee =
        trade?.let { json("N" to it.commissionAsset, "n" to it.commission.written()) } ?: json()
    exchange.push(
        product,
        json(
            "e" to "ORDER_TRADE_UPDATE",
            "E" to now(),
            "T" to order.updated,
            "o" to
                JsonObject(
                    json(
                        "s" to order.symbol,
                        "c" to order.clientId,
                        "S" to order.side,
                        "o" to order.type,
                        "f" to order.timeInForce,
                        "q" to order.quantity.toPlainString(),
                        "p" to order.price.toPlainString(),
                        "ap" to order.averagePrice.toPlainString(),
                        "sp" to "0",
                        "x" to execution,
                        "X" to order.status,
                        "i" to order.id,
                        "l" to (trade?.quantity?.toPlainString() ?: "0"),
                        "z" to order.executed.toPlainString(),
                        "L" to (trade?.price?.toPlainString() ?: "0"),
                        "T" to order.updated,
                        "t" to (trade?.id ?: 0),
                        "m" to false,
                        "R" to order.reduceOnly,
                        "wt" to "CONTRACT_PRICE",
                        "ot" to order.type,
                        "ps" to order.positionSide,
                        "cp" to false,
                        "rp" to (trade?.realized?.written() ?: "0"),
                        "si" to (order.algoId ?: 0),
                        "ss" to if (order.algoId == null) 0 else -1,
                    ) + fee)))
  }

  private fun reportAlgo(algo: FakeBinanceAlgoOrder) {
    val became =
        algo.became?.let {
          json(
              "ap" to it.averagePrice.toPlainString(),
              "aq" to it.executed.toPlainString(),
              "act" to it.type)
        } ?: json()
    exchange.push(
        product,
        json(
            "e" to "ALGO_UPDATE",
            "E" to now(),
            "T" to algo.updated,
            "o" to
                JsonObject(
                    json(
                        "caid" to algo.clientId,
                        "aid" to algo.id,
                        "at" to "CONDITIONAL",
                        "o" to algo.type,
                        "s" to algo.asks.symbol,
                        "S" to algo.asks.side,
                        "ps" to algo.asks.positionSide,
                        "f" to algo.asks.timeInForce,
                        "q" to algo.asks.quantity.toPlainString(),
                        "X" to algo.status,
                        "ai" to algo.became?.id?.toString().orEmpty(),
                        "tp" to algo.triggerPrice.toPlainString(),
                        "p" to algo.asks.price.toPlainString(),
                        "V" to "EXPIRE_MAKER",
                        "wt" to algo.workingType,
                        "pm" to "NONE",
                        "cp" to false,
                        "pP" to false,
                        "R" to algo.asks.reduceOnly,
                        "tt" to algo.triggered,
                        "gtd" to 0,
                        "rm" to algo.failure,
                    ) + became)))
  }

  private companion object {
    val CONDITIONAL_TYPES = setOf("STOP", "STOP_MARKET", "TAKE_PROFIT", "TAKE_PROFIT_MARKET")
    val FEE = BigDecimal("0.0005")
    val MAINTENANCE = BigDecimal("0.004")
    val WEEK = 7.days.inWholeMilliseconds
  }
}
