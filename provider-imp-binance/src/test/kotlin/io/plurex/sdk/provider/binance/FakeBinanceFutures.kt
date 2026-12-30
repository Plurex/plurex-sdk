package io.plurex.sdk.provider.binance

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
 * The USDⓈ-M or the COIN-M account of a Binance in memory: a wallet for each asset it is margined
 * in, across its positions, a leverage for each symbol, its positions, and its orders, trades and
 * income. Nothing is funded or liquidated.
 */
internal class FakeBinanceFutures(exchange: FakeBinanceExchange, product: BinanceProduct) :
    FakeBinanceAccount(exchange, product) {
  private val inverse = product == BinanceProduct.coinm

  /** One side of a position: [size] is under zero where it is short. */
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

  /** The leverage of each symbol, which is 20 until it is set. */
  val leverages = mutableMapOf<String, Int>()
  private val positions = mutableMapOf<Pair<String, String>, Position>()
  private val income = mutableListOf<Income>()

  /** Whether the account has no position. */
  fun flat(): Boolean = positions.values.all { it.size.signum() == 0 }

  /** Puts [amount] of [asset] in the wallet, as a transfer from the spot account does. */
  fun transfer(asset: String, amount: BigDecimal) = post("TRANSFER", asset, amount, null)

  override fun answer(request: Asked): JsonElement {
    val account = if (inverse) "v1" else "v3"
    return when ("${request.method} ${request.path}") {
      "GET $account/balance" -> assets().map { balance(it) }.listed()
      "GET $account/account" -> account()
      "GET $account/positionRisk" -> positionRisk(request)
      "GET v1/positionSide/dual" -> json("dualSidePosition" to exchange.hedged)
      "POST v1/positionSide/dual" -> setHedged(request.need("dualSidePosition") == "true")
      "POST v1/leverage" -> setLeverage(request)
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

  /** One mode for the two futures accounts, set while neither has an order or a position. */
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
    if (leverage !in 1..125) refuse(-4028, "Leverage $leverage is not valid")
    leverages[symbol.symbol] = leverage
    return json(
        "leverage" to leverage,
        (if (inverse) "maxQty" else "maxNotionalValue") to "1000",
        "symbol" to symbol.symbol)
  }

  private fun leverage(symbol: BinanceSymbol): Int = leverages[symbol.symbol] ?: 20

  private fun assets(): Set<String> =
      if (inverse) wallets.keys + listed.values.mapNotNull { it.marginAsset } else wallets.keys

  private fun wallet(asset: String): BigDecimal = wallets[asset] ?: BigDecimal.ZERO

  private fun mark(symbol: BinanceSymbol): BigDecimal = exchange.market.mark(product, symbol.symbol)

  /** What [size] of a symbol is worth at [price], in the asset the symbol is margined in. */
  private fun worth(symbol: BinanceSymbol, size: BigDecimal, price: BigDecimal): BigDecimal =
      if (inverse) size.multiply(symbol.contractSize).divide(price, MathContext.DECIMAL64)
      else size * price

  /** What a position of [size] from [entry] has made at [price], in its margin asset. */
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
            sum + margin(listed.getValue(order.symbol), order.quantity, order.price)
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
   * USDⓈ-M answers with the symbols that have a position or an open order, and COIN-M with every
   * contract of the pair that is trading. A hedged account's position is two rows on USDⓈ-M and on
   * COIN-M three, of which the one for both sides is empty.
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
    val price = if (limited) request.needDecimal("price") else BigDecimal.ZERO
    if (!limited) {
      request.refuseSent("price")
      request.refuseSent("timeInForce")
    }
    val quantity = request.needDecimal("quantity")
    val positionSide = request.parameters["positionSide"] ?: "BOTH"
    if (exchange.hedged != (positionSide != "BOTH"))
        refuse(-4061, "Order's position side does not match user's setting.")
    if (exchange.hedged) request.refuseSent("reduceOnly")
    val clientId = request.newClientId { refuse(-4116, "ClientOrderId is duplicated.") }
    val order =
        FakeBinanceOrder(
            id = nextOrderId(),
            clientId = clientId,
            symbol = symbol.symbol,
            side = side,
            type = type,
            timeInForce = timeInForce,
            quantity = quantity,
            price = price,
            time = now(),
            positionSide = positionSide,
            reduceOnly = request.parameters["reduceOnly"] == "true",
        )
    requireFilters(symbol, order)
    val (bid, ask) = best(symbol.symbol)
    val touch = if (order.buys) ask else bid
    val takes = !limited || if (order.buys) price >= ask else price <= bid
    requireRoom(symbol, order, if (limited) price else touch)

    // USDⓈ-M refuses an order that cannot do what it says, and keeps nothing of it. COIN-M
    // documents no such refusal: there the order expires.
    val fails = if (timeInForce == "GTX") takes else timeInForce == "FOK" && !takes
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
    report(order, "NEW")
    if (fails || (timeInForce == "IOC" && !takes)) {
      order.status = "EXPIRED"
      report(order, "EXPIRED")
    } else if (takes) fill(symbol, order, touch)
    return answered(order)
  }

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

  /** Whether an order can only make a position smaller. */
  private fun reduces(order: FakeBinanceOrder): Boolean =
      when (order.positionSide) {
        "LONG" -> !order.buys
        "SHORT" -> order.buys
        else -> order.reduceOnly
      }

  /** An order that reduces needs a position to reduce, and any other the margin to open with. */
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

  /** The order trades whole at [price], for a fee of a twentieth of a percent of its value. */
  private fun fill(symbol: BinanceSymbol, order: FakeBinanceOrder, price: BigDecimal) {
    val asset = symbol.marginAsset!!
    val position =
        positions.getOrPut(order.symbol to order.positionSide) {
          Position(BigDecimal.ZERO, BigDecimal.ZERO)
        }
    val change = if (order.buys) order.quantity else order.quantity.negate()
    val before = position.size
    var realized = BigDecimal.ZERO
    if (before.signum() == 0 || before.signum() == change.signum()) {
      position.entry = averageEntry(symbol, before.abs(), position.entry, order.quantity, price)
    } else {
      val closed = before.abs().min(order.quantity) * BigDecimal(before.signum())
      realized = profit(symbol, closed, position.entry, price).setScale(8, RoundingMode.HALF_UP)
      if (order.quantity > before.abs()) position.entry = price
    }
    position.size = before + change
    val value = worth(symbol, order.quantity, price)
    val fee = value.multiply(FEE).setScale(8, RoundingMode.DOWN)
    order.executed = order.quantity
    order.other = value
    order.averagePrice = price
    order.status = "FILLED"
    order.updated = now()
    val trade =
        FakeBinanceTrade(
            nextTradeId(), order, price, order.quantity, value, fee, asset, realized, now())
    trades += trade
    post("COMMISSION", asset, fee.negate(), trade)
    if (realized.signum() != 0) post("REALIZED_PNL", asset, realized, trade)
    exchange.push(product, accountUpdate(symbol, order.positionSide, position))
    report(order, "TRADE", trade)
  }

  /** The price a position of both sizes would have been opened at whole. */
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

  /** Binance numbers the rows of each kind of income on their own. */
  private fun post(type: String, asset: String, amount: BigDecimal, trade: FakeBinanceTrade?) {
    wallets[asset] = wallet(asset) + amount
    val number = income.count { it.type == type } + 1L
    income += Income(type, number, asset, amount, trade?.id?.toString() ?: "TRANSFER", now(), trade)
  }

  private fun cancel(order: FakeBinanceOrder): JsonObject {
    order.status = "CANCELED"
    order.updated = now()
    report(order, "CANCELED")
    return answered(order)
  }

  /** An order as it is answered when it is placed or cancelled: not when, nor what it traded at. */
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

  /** Binance finds an order for ninety days, and for three where it was closed with no trade. */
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
              // A number on USDⓈ-M, and the same written as text on COIN-M.
              "tranId" to if (inverse) it.number.toString() else it.number,
              "tradeId" to it.trade?.id?.toString().orEmpty(),
          )
        }
        .listed()
  }

  /** The time a history is asked for: the last seven days where neither end of it is given. */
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
                    ) + fee)))
  }

  private companion object {
    val FEE = BigDecimal("0.0005")
    val MAINTENANCE = BigDecimal("0.004")
    val WEEK = 7.days.inWholeMilliseconds
  }
}
