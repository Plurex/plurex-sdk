package io.plurex.sdk.provider.binance.host.orders

import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Fill
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderOrigin
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.TimeBound
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.cancelEach
import io.plurex.sdk.execution.cancelResult
import io.plurex.sdk.execution.each
import io.plurex.sdk.execution.inOrderGiven
import io.plurex.sdk.execution.isClosed
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.orderAlreadyClosed
import io.plurex.sdk.execution.orderNotFound
import io.plurex.sdk.execution.requireAccepts
import io.plurex.sdk.execution.requireNoCursor
import io.plurex.sdk.execution.words
import io.plurex.sdk.provider.binance.client.BINANCE_JSON
import io.plurex.sdk.provider.binance.client.BinanceAccountTrade
import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceOrder
import io.plurex.sdk.provider.binance.client.BinanceOrderType
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSend
import io.plurex.sdk.provider.binance.client.BinanceTimeInForce
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.host.BINANCE_FUTURES_RETENTION
import io.plurex.sdk.provider.binance.host.BINANCE_FUTURES_WINDOW
import io.plurex.sdk.provider.binance.host.Dated
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import io.plurex.sdk.provider.binance.host.markets.NamedSymbol
import io.plurex.sdk.provider.binance.host.pageBack
import io.plurex.sdk.provider.binance.host.pageOfWindows
import io.plurex.sdk.provider.binance.host.rowsBetween
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

/** The most orders and trades spot and USDⓈ-M list in one answer; COIN-M lists fewer orders. */
private const val HISTORY_PAGE = 1000
private const val COINM_ORDERS_PAGE = 100

/** How many pages of one order's trades are followed: more than any order's trades fill. */
private const val MOST_PAGES_OF_ONE_ORDER = 20

/**
 * An account's orders and fills on Binance. Binance finds an order only within its symbol, so an
 * order's ID is the market's name and Binance's own number ([toOrderId]), and one that does not
 * read as that is the ID of no order. Every listing but that of the open orders is of one market
 * for the same reason.
 *
 * A futures order that waits for a trigger is held by Binance's algo service, which numbers it
 * apart, so its ID says so ([toAlgoOrderId]). When its trigger is reached the service places an
 * order in the matching engine, with a number of its own. To the host the two are one order, under
 * the ID it was placed with: that ID reads, cancels and lists the fills of what it became.
 */
class BinanceOrders(
    private val client: BinanceClientApi,
    private val markets: BinanceMarkets,
    private val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    private val clock: Clock = Clock.System,
) {
  /** What the algo orders the host knows of became, which its listings and its stream share. */
  internal val fired = BinanceFiredOrders()

  /**
   * Places [order] exactly as it is stated, once it has passed the rules of its market. Spot
   * answers with the order as it stands once the matching engine has taken it, which is the answer.
   * A futures API's answer leaves out what an order traded at, so there the answer is what was
   * asked for under the ID Binance gave it, pending, and the order is read for the rest. An order
   * for the algo service is answered as the service took it.
   */
  suspend fun submit(credential: Credential.ApiKey, order: NewOrder): Order {
    val market = markets.get(order.instrument)
    market.requireAccepts(order)
    val type = order.type
    requirePostOnlyRests(type)
    val product = order.instrument.product()
    val spot = product == BinanceProduct.spot
    if (!spot && (type is NewOrder.TriggerLimit || type is NewOrder.TriggerMarket))
        return submitAlgo(credential, order, market)
    val side = order.side.toBinanceSide()
    val parameters = mutableListOf<Pair<String, String?>>("symbol" to market.symbol, "side" to side)
    fun limit(size: BigDecimal, price: BigDecimal, timeInForce: LimitOrderTif, postOnly: Boolean) {
      if (postOnly && spot) {
        parameters += "type" to BinanceOrderType.LIMIT_MAKER
      } else {
        parameters += "type" to BinanceOrderType.LIMIT
        parameters += "timeInForce" to if (postOnly) BinanceTimeInForce.GTX else timeInForce.name
      }
      parameters += "quantity" to size.toPlainString()
      parameters += "price" to price.toPlainString()
    }
    when (type) {
      is NewOrder.Limit -> limit(type.size, type.price, type.timeInForce, type.postOnly)
      is NewOrder.Market -> {
        parameters += "type" to BinanceOrderType.MARKET
        parameters +=
            when (val sizing = type.sizing) {
              is MarketSizing.Size -> "quantity" to sizing.size.toPlainString()
              is MarketSizing.Notional -> "quoteOrderQty" to sizing.notional.toPlainString()
            }
      }
      is NewOrder.TriggerLimit -> {
        parameters += "type" to spotTriggerType(order.side, type.trigger.stated(), limit = true)
        parameters += "timeInForce" to type.timeInForce.name
        parameters += "quantity" to type.size.toPlainString()
        parameters += "price" to type.price.toPlainString()
        parameters += "stopPrice" to type.trigger.price.toPlainString()
      }
      is NewOrder.TriggerMarket -> {
        parameters += "type" to spotTriggerType(order.side, type.trigger.stated(), limit = false)
        parameters += "quantity" to type.sizing.quantity()
        parameters += "stopPrice" to type.trigger.price.toPlainString()
      }
    }
    if (!spot) parameters += order.positionParameters()
    parameters += "newClientOrderId" to order.clientOrderId
    parameters += "newOrderRespType" to "RESULT"
    val placed =
        client
            .signedSend(BinanceSend.POST, credential, product, product.path("order"), parameters)
            .read<BinanceOrder>()
    if (spot) return placed.toOrder(market.instrument)
    // A futures API answers with the time it took the order, as the time of its last change. That
    // is when the order was made, and the clock stands in for that alone where Binance gives none.
    val taken = placed.updateTime?.let { Instant.fromEpochMilliseconds(it) }
    return Order(
        id = placed.orderId.toOrderId(order.instrument),
        createdAt = taken ?: clock.now(),
        updatedAt = taken,
        side = order.side,
        instrument = order.instrument,
        state = OrderState.PENDING,
        sizeTraded = BigDecimal.ZERO,
        clientOrderId = order.clientOrderId,
        origin = OrderOrigin.User,
        reduceOnly = order.reduceOnly,
        positionEffect = order.positionEffect,
        type =
            when (type) {
              is NewOrder.Limit ->
                  Order.Limit(type.size, type.price, type.timeInForce, type.postOnly)
              is NewOrder.Market -> Order.Market(type.sizing, type.timeInForce)
              is NewOrder.TriggerLimit,
              is NewOrder.TriggerMarket -> error("A futures trigger order is the algo service's")
            },
    )
  }

  suspend fun get(credential: Credential.ApiKey, order: OrderIdentifier): Order =
      find(credential, order) ?: throw ExecutionHostException(orderNotFound(order.words()))

  /** Each order asked for with its own read, since Binance reads one at a time. */
  suspend fun getSeveral(credential: Credential.ApiKey, orders: OrderIdentifiers): List<Order> =
      orders.each().mapNotNull { (_, order) -> find(credential, order) }

  /**
   * The open orders, newest first, all in one page: Binance lists every open order of a symbol or
   * of an account at once. Those of an account are the open orders of each of the host's APIs. The
   * orders of a futures API are those in its matching engine and those its algo service holds.
   */
  suspend fun listOpen(
      credential: Credential.ApiKey,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> {
    requireNoCursor(cursor)
    val open =
        when (scope) {
          OrdersScope.Global -> openOrders(credential)
          is OrdersScope.ByInstrument -> {
            val market = markets.named(scope.instrument)
            val product = scope.instrument.product()
            val orders = openIn(credential, product, market.symbol)
            openAs(credential, product, orders, openAlgoIn(credential, product, market.symbol)) {
              market
            }
          }
        }
    return Page(open.filterNot { it.state.isClosed() }.sortedByDescending { it.createdAt })
  }

  /**
   * The closed orders of one market, newest first by when they were made, which is the time
   * Binance's history is asked by and the time a bound is on. Binance lists the orders of a symbol
   * and has no listing of an account's, so there is none of every market.
   *
   * Spot answers with the newest orders made by a time, so its history is followed a page at a time
   * for as far back as Binance keeps it. A futures API answers a window of seven days, so its
   * history is followed a window at a time, for the ninety days Binance keeps an order.
   *
   * An algo order that closed before its trigger is listed by when it was placed. One that became
   * an order is listed once: under its own ID where the two were made in the same window, and
   * otherwise in the window of the order it became, under that order's ID, so that a listing
   * bounded from a time on does not leave out an order that traded after it.
   */
  suspend fun listClosed(
      credential: Credential.ApiKey,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> {
    val instrument =
        (query.scope as? OrdersScope.ByInstrument)?.instrument
            ?: throw binanceError(
                ErrorCodes.NOT_SUPPORTED,
                "Binance lists closed orders for only one market at a time")
    val market = markets.named(instrument)
    val product = instrument.product()
    val now = clock.now()
    val before = (query.bound as? TimeBound.Before)?.before
    val after = (query.bound as? TimeBound.After)?.after?.toEpochMilliseconds()
    val newest = minOf(before ?: now, now).toEpochMilliseconds()
    val scope = "${instrument.name()} ${query.bound.words()}"
    suspend fun rows(listing: String, from: Long?, to: Long?, limit: Int) =
        client.signedGet(
            credential,
            product,
            product.path(listing),
            listOf(
                "symbol" to market.symbol,
                "startTime" to from?.toString(),
                "endTime" to to?.toString(),
                "limit" to limit.toString()))
    suspend fun orders(from: Long?, to: Long?, limit: Int): List<BinanceOrder> =
        rows("allOrders", from, to, limit).read()
    fun List<Order>.closed() =
        filter { it.state.isClosed() }
            .sortedWith(compareByDescending<Order> { it.createdAt }.thenByDescending { it.id })

    if (product == BinanceProduct.spot) {
      val (rows, next) =
          pageBack(
              CLOSED_ORDER_CURSORS,
              scope,
              cursor,
              newest,
              HISTORY_PAGE,
              numberOf = BinanceOrder::orderId,
              timeOf = { it.time ?: 0 }) { to ->
                orders(from = null, to = to, limit = HISTORY_PAGE)
              }
      // A listing bounded from a time on ends at the first order made before it.
      val within = rows.filter { after == null || (it.time ?: 0) >= after }
      return Page(
          within.map { it.toOrder(instrument) }.closed(), next.takeIf { within.size == rows.size })
    }
    val limit = if (product == BinanceProduct.coinm) COINM_ORDERS_PAGE else HISTORY_PAGE
    val kept = (now - BINANCE_FUTURES_RETENTION).toEpochMilliseconds()
    return pageOfWindows(
        CLOSED_ORDER_CURSORS, scope, cursor, newest, oldest = maxOf(after ?: kept, kept)) { from, to
          ->
          val made =
              rowsBetween(from, to, limit) { start, end ->
                    orders(start, end, limit).map { Dated(it, it.time ?: 0, it.orderId.toString()) }
                  }
                  .map { it.row }
          val algo =
              rowsBetween(from, to, limit) { start, end ->
                    rows("allAlgoOrders", start, end, limit).read<List<BinanceAlgoOrder>>().map {
                      Dated(it, it.createTime ?: 0, it.algoId.toString())
                    }
                  }
                  .map { it.row }
                  .filter { (it.createTime ?: 0) in from..to }
          val became = algo.mapNotNull { row -> row.becameOrderId?.let { it to row } }.toMap()
          val unfired = algo.filter { it.becameOrderId == null }.map { it.toOrder(instrument) }
          (made.map { became[it.orderId]?.toOrder(instrument, it) ?: it.toOrder(instrument) } +
                  unfired)
              .closed()
        }
  }

  /**
   * The fills of one order or of one market, newest first. Binance lists the trades of a symbol and
   * has no listing of an account's, so there is none of every market. A market's are followed back
   * as its closed orders are. The fills of an algo order are those of the order it became, under
   * the ID that was asked for; in a market's listing a fill names the order that traded.
   */
  suspend fun listFills(
      credential: Credential.ApiKey,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> {
    var ofAlgo: String? = null
    val (market, order) =
        when (query) {
          is FillsQuery.ByOrderId -> {
            val id =
                parseOrderId(query.orderId)
                    ?: throw ExecutionHostException(orderNotFound("order ${query.orderId}"))
            val named = markets.named(id.instrument)
            val algoId = id.algoId()
            if (algoId == null) named to id.nativeId
            else {
              requireNoCursor(cursor)
              ofAlgo = query.orderId
              val became =
                  algoOrder(credential, named, "algoId" to algoId.toString())?.becameOrderId
              named to (became?.toString() ?: return Page(emptyList()))
            }
          }
          is FillsQuery.ByInstrument -> markets.named(query.instrument) to null
          FillsQuery.Global ->
              throw binanceError(
                  ErrorCodes.NOT_SUPPORTED, "Binance lists fills for only one market at a time")
        }
    val product = market.instrument.product()
    val spot = product == BinanceProduct.spot
    suspend fun trades(vararg bounds: Pair<String, String?>) =
        client
            .signedGet(
                credential,
                product,
                product.path(if (spot) "myTrades" else "userTrades"),
                listOf("symbol" to market.symbol) + bounds + ("limit" to HISTORY_PAGE.toString()))
            .read<List<BinanceAccountTrade>>()
    fun List<BinanceAccountTrade>.fills() =
        distinctBy { it.id }
            .sortedWith(
                compareByDescending<BinanceAccountTrade> { it.time }.thenByDescending { it.id })
            .map { trade ->
              val fill = trade.toFill(market)
              ofAlgo?.let { fill.copy(orderId = it) } ?: fill
            }

    if (order != null) {
      // One order's trades are few: they are read from the first on, and are one page.
      requireNoCursor(cursor)
      if (!spot) {
        // A futures API lists trades within seven days, the last seven unless it is told which,
        // so an order's are asked for from when it was made to when it last changed.
        val native =
            // An order the account never had has no fills, as on spot.
            matched(credential, market, "orderId" to order) ?: return Page(emptyList())
        val now = clock.now().toEpochMilliseconds()
        var from = native.time ?: (now - BINANCE_FUTURES_WINDOW.inWholeMilliseconds + 1)
        val to = maxOf(from, minOf(native.updateTime ?: now, now))
        val all = mutableListOf<BinanceAccountTrade>()
        while (from <= to) {
          val until = minOf(from + BINANCE_FUTURES_WINDOW.inWholeMilliseconds - 1, to)
          all +=
              rowsBetween(from, until, HISTORY_PAGE) { start, end ->
                    trades(
                            "orderId" to order,
                            "startTime" to start.toString(),
                            "endTime" to end.toString())
                        .map { Dated(it, it.time, it.id.toString()) }
                  }
                  .map { it.row }
          from = until + 1
        }
        return Page(all.filter { it.orderId.toString() == order }.fills())
      }
      val all = mutableListOf<BinanceAccountTrade>()
      var from: Long? = null
      repeat(MOST_PAGES_OF_ONE_ORDER) {
        val page = trades("orderId" to order, "fromId" to from?.toString())
        all += page
        if (page.size < HISTORY_PAGE)
            return Page(all.filter { it.orderId.toString() == order }.fills())
        from = page.maxOf { it.id } + 1
      }
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE,
          "Order ${query.words()} has more than ${MOST_PAGES_OF_ONE_ORDER * HISTORY_PAGE} trades")
    }
    val now = clock.now()
    val scope = market.instrument.name()
    if (spot) {
      val (rows, next) =
          pageBack(
              FILL_CURSORS,
              scope,
              cursor,
              newest = null,
              HISTORY_PAGE,
              numberOf = BinanceAccountTrade::id,
              timeOf = BinanceAccountTrade::time) { to ->
                trades("endTime" to to?.toString())
              }
      return Page(rows.fills(), next)
    }
    return pageOfWindows(
        FILL_CURSORS,
        scope,
        cursor,
        newest = now.toEpochMilliseconds(),
        oldest = (now - BINANCE_FUTURES_RETENTION).toEpochMilliseconds()) { from, to ->
          rowsBetween(from, to, HISTORY_PAGE) { start, end ->
                trades("startTime" to start.toString(), "endTime" to end.toString()).map {
                  Dated(it, it.time, it.id.toString())
                }
              }
              .map { it.row }
              .fills()
        }
  }

  /**
   * Cancels one order. Binance answers a cancel of an order it has closed as it answers one of an
   * order it never held, so an order that is not found is read, to say which of the two it is. The
   * read is what tells them apart, so when it fails this throws what it failed with: the caller is
   * never told that an order does not exist when the host could not find out.
   *
   * An order the algo service holds is cancelled there, and once it has become an order in the
   * matching engine, that order is cancelled. A client's ID is the matching engine's order first.
   */
  suspend fun cancel(credential: Credential.ApiKey, order: OrderIdentifier) {
    val located = located(order) ?: throw ExecutionHostException(orderNotFound(order.words()))
    val (market, parameter) = located
    if (located.algo) return cancelAlgo(credential, market, parameter)
    try {
      cancelMatched(credential, market, parameter)
    } catch (e: ExecutionHostException) {
      if (e.error.code != ErrorCodes.ORDER_NOT_FOUND) throw e
      val waiting = located.clientAlgoId?.let { algoOrder(credential, market, it) }
      if (waiting != null) {
        val open = !became(credential, market, waiting).state.isClosed()
        if (open) return cancelAlgo(credential, market, "algoId" to waiting.algoId.toString())
      }
      throw closedOr(e, read(credential, located))
    }
  }

  /** A result for each identifier as it was given, in the order given: each is its own cancel. */
  suspend fun cancelSeveral(
      credential: Credential.ApiKey,
      orders: OrderIdentifiers,
  ): List<CancelResult> {
    val named = orders.each()
    val results =
        named
            .distinctBy { (identifier, _) -> identifier }
            .map { (identifier, order) -> cancelResult(identifier) { cancel(credential, order) } }
    return named.map { (identifier, _) -> identifier }.inOrderGiven(results)
  }

  /**
   * Cancels every open order of a market, which Binance does in one request, or of the account,
   * which it does not: there every symbol that has an open order is cancelled in turn. It goes by
   * Binance's own symbols, so it cancels the orders the host leaves out of its listings too, and
   * one whose market it cannot tell holds up no other. A listing that cannot be read is a cancel
   * that failed, unless none can.
   */
  suspend fun cancelAll(credential: Credential.ApiKey, scope: OrdersScope) {
    when (scope) {
      is OrdersScope.ByInstrument -> {
        val cancels =
            cancelsIn(
                credential, scope.instrument.product(), markets.named(scope.instrument).symbol)
        val failed =
            cancels.mapNotNull { cancel ->
              try {
                cancel()
                null
              } catch (e: ExecutionHostException) {
                e
              }
            }
        if (failed.size == cancels.size) throw failed.first()
        cancelEach(failed.map { suspend { throw it } })
      }
      OrdersScope.Global -> {
        suspend fun listing(symbols: suspend () -> List<String>) =
            try {
              Result.success(symbols().distinct())
            } catch (e: ExecutionHostException) {
              Result.failure(e)
            }
        val listings =
            products.flatMap { product ->
              listOfNotNull(
                  product to listing { openIn(credential, product).map { it.symbol } },
                  (product to listing { openAlgoIn(credential, product).map { it.symbol } })
                      .takeIf { product != BinanceProduct.spot })
            }
        if (listings.all { (_, symbols) -> symbols.isFailure })
            listings.firstOrNull()?.second?.getOrThrow()
        val open =
            listings
                .flatMap { (product, symbols) ->
                  symbols.getOrDefault(emptyList()).map { product to it }
                }
                .distinct()
        cancelEach(
            open.flatMap { (product, symbol) -> cancelsIn(credential, product, symbol) } +
                listings.mapNotNull { (_, symbols) ->
                  symbols.exceptionOrNull()?.let { suspend { throw it } }
                })
      }
    }
  }

  /**
   * Every open order of the account, on each of the host's APIs, but those the host leaves out. An
   * order that waits for a trigger is among them, and so is what it became.
   */
  internal suspend fun openOrders(credential: Credential.ApiKey): List<Order> =
      BinanceProduct.entries
          .filter { it in products }
          .flatMap { product ->
            val orders = openIn(credential, product)
            openAs(credential, product, orders, openAlgoIn(credential, product)) { symbol ->
              markets.named(product, symbol)
            }
          }

  /**
   * The order of [product]'s algo service numbered [algoId], as the service has it now, or null
   * when it has none.
   */
  internal suspend fun algoOrder(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      algoId: Long,
  ): BinanceAlgoOrder? = algoOrder(credential, product, "algoId" to algoId.toString())

  /**
   * Places a futures order that waits for a trigger, through the algo service. The service answers
   * with the order as it holds it.
   */
  private suspend fun submitAlgo(
      credential: Credential.ApiKey,
      order: NewOrder,
      market: Market,
  ): Order {
    val product = order.instrument.product()
    val type = order.type
    val trigger =
        when (type) {
          is NewOrder.TriggerLimit -> type.trigger
          is NewOrder.TriggerMarket -> type.trigger
          is NewOrder.Limit,
          is NewOrder.Market -> error("An order with no trigger is the matching engine's")
        }
    val limit = type is NewOrder.TriggerLimit
    val parameters =
        mutableListOf<Pair<String, String?>>(
            "algoType" to CONDITIONAL,
            "symbol" to market.symbol,
            "side" to order.side.toBinanceSide(),
            "type" to futuresTriggerType(order.side, trigger.stated(), limit),
            "triggerPrice" to trigger.price.toPlainString(),
            "workingType" to workingType(trigger.reference))
    when (type) {
      is NewOrder.TriggerLimit -> {
        parameters +=
            "timeInForce" to if (type.postOnly) BinanceTimeInForce.GTX else type.timeInForce.name
        parameters += "quantity" to type.size.toPlainString()
        parameters += "price" to type.price.toPlainString()
      }
      is NewOrder.TriggerMarket -> parameters += "quantity" to type.sizing.quantity()
      is NewOrder.Limit,
      is NewOrder.Market -> Unit
    }
    parameters += order.positionParameters()
    parameters += "clientAlgoId" to order.clientOrderId
    parameters += "newOrderRespType" to "RESULT"
    return client
        .signedSend(BinanceSend.POST, credential, product, product.path("algoOrder"), parameters)
        .read<BinanceAlgoOrder>()
        .toOrder(market.instrument)
  }

  private suspend fun cancelMatched(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      parameter: Pair<String, String>,
  ) {
    val product = market.instrument.product()
    client.signedSend(
        BinanceSend.DELETE,
        credential,
        product,
        product.path("order"),
        listOf("symbol" to market.symbol, parameter))
  }

  /**
   * Cancels an order of the algo service, or the order it became. The service finds an order by its
   * number alone, so the order is read first, to hold it to the market its ID names and to tell
   * which of the two there is to cancel. Its trigger can be reached between the read and the
   * cancel, so a cancel the service refuses is followed by one more read.
   */
  private suspend fun cancelAlgo(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      parameter: Pair<String, String>,
  ) {
    val product = market.instrument.product()
    suspend fun held() =
        algoOrder(credential, market, parameter)
            ?: throw ExecutionHostException(orderNotFound("order ${parameter.second}"))
    suspend fun cancelBecame(orderId: Long, algo: BinanceAlgoOrder) {
      try {
        cancelMatched(credential, market, "orderId" to orderId.toString())
      } catch (e: ExecutionHostException) {
        if (e.error.code != ErrorCodes.ORDER_NOT_FOUND) throw e
        throw closedOr(e, became(credential, market, algo))
      }
    }

    val algo = held()
    algo.becameOrderId?.let {
      return cancelBecame(it, algo)
    }
    val state = algo.toOrder(market.instrument).state
    if (state.isClosed())
        throw ExecutionHostException(
            orderAlreadyClosed("order ${algo.algoId.toAlgoOrderId(market.instrument)}", state))
    try {
      client.signedSend(
          BinanceSend.DELETE,
          credential,
          product,
          product.path("algoOrder"),
          listOf("algoId" to algo.algoId.toString()))
    } catch (e: ExecutionHostException) {
      if (e.error.code !in REFUSALS) throw e
      val since = held()
      since.becameOrderId?.let {
        return cancelBecame(it, since)
      }
      throw closedOr(e, since.toOrder(market.instrument))
    }
  }

  /** What a cancel that Binance refused with [refusal] failed for, once the order is read. */
  private fun closedOr(refusal: ExecutionHostException, held: Order?): ExecutionHostException =
      if (held == null || !held.state.isClosed()) refusal
      else
          ExecutionHostException(
              orderAlreadyClosed("order ${held.id}", held.state)
                  .copy(
                      nativeCode = refusal.error.nativeCode,
                      nativeDescription = refusal.error.nativeDescription),
              refusal)

  /**
   * What cancels every open order of a symbol. The orders that wait for a trigger are cancelled
   * before those in the matching engine, so one whose trigger is reached meanwhile is cancelled
   * there.
   */
  private fun cancelsIn(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
  ): List<suspend () -> Unit> {
    val listings =
        if (product == BinanceProduct.spot) listOf("openOrders")
        else listOf("algoOpenOrders", "allOpenOrders")
    return listings.map { listing ->
      suspend { cancelListing(credential, product, listing, symbol) }
    }
  }

  /** Spot refuses to cancel every order of a symbol that has none, which is nothing to cancel. */
  private suspend fun cancelListing(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      listing: String,
      symbol: String,
  ) {
    try {
      client.signedSend(
          BinanceSend.DELETE,
          credential,
          product,
          product.path(listing),
          listOf("symbol" to symbol))
    } catch (e: ExecutionHostException) {
      if (e.error.code != ErrorCodes.ORDER_NOT_FOUND) throw e
    }
  }

  private suspend fun openIn(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String? = null,
  ): List<BinanceOrder> =
      client
          .signedGet(credential, product, product.path("openOrders"), listOf("symbol" to symbol))
          .read()

  /** The conditional orders the algo service lists as open, and none on spot, which has no such. */
  private suspend fun openAlgoIn(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String? = null,
  ): List<BinanceAlgoOrder> {
    if (product == BinanceProduct.spot) return emptyList()
    return client
        .signedGet(
            credential,
            product,
            product.path("openAlgoOrders"),
            listOf("algoType" to CONDITIONAL, "symbol" to symbol))
        .read()
  }

  /**
   * The open orders of an API as the host's, each once: an order that was an algo order is given
   * under the ID it was placed with, whether the algo service still lists it or the host was told
   * before what it became. One the service lists as fired, and the matching engine did not list, is
   * read, since it may have been made between the two listings.
   */
  private suspend fun openAs(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      orders: List<BinanceOrder>,
      algo: List<BinanceAlgoOrder>,
      named: suspend (symbol: String) -> NamedSymbol?,
  ): List<Order> {
    algo.forEach { fired.learn(product, it) }
    val inEngine = orders.map { it.symbol to it.orderId }.toSet()
    val matched =
        orders.mapNotNull { order ->
          val market = named(order.symbol) ?: return@mapNotNull null
          val was = fired.of(product, order.symbol, order.orderId)
          was?.toOrder(market.instrument, order) ?: order.toOrder(market.instrument)
        }
    val held =
        algo
            .filterNot { row -> row.becameOrderId?.let { row.symbol to it } in inEngine }
            .mapNotNull { row -> named(row.symbol)?.let { became(credential, it, row) } }
    return matched + held
  }

  private suspend fun find(credential: Credential.ApiKey, order: OrderIdentifier): Order? =
      located(order)?.let { read(credential, it) }

  /** Where an order is looked for: its market, and what Binance is asked for it by. */
  private data class Located(
      val market: NamedSymbol,
      val parameter: Pair<String, String>,
      /** Whether [parameter] is the algo service's. */
      val algo: Boolean = false,
      /** What the algo service is asked by, where the matching engine has no such order. */
      val clientAlgoId: Pair<String, String>? = null,
  )

  /**
   * Where an order is, or null for an ID that is none of this host's. A client's ID is found only
   * with its market, which the capabilities say, and on a futures API may be of either service.
   */
  private fun located(order: OrderIdentifier): Located? =
      when (order) {
        is OrderIdentifier.ById ->
            parseOrderId(order.orderId)?.let { id ->
              val algoId = id.algoId()
              Located(
                  markets.named(id.instrument),
                  if (algoId == null) "orderId" to id.nativeId else "algoId" to algoId.toString(),
                  algo = algoId != null)
            }
        is OrderIdentifier.ByClientOrderIdForInstrument ->
            Located(
                markets.named(order.instrument),
                "origClientOrderId" to order.clientOrderId,
                clientAlgoId =
                    ("clientAlgoId" to order.clientOrderId).takeIf {
                      order.instrument.product() != BinanceProduct.spot
                    })
        is OrderIdentifier.ByClientOrderId ->
            throw binanceError(
                ErrorCodes.NOT_SUPPORTED,
                "Binance finds an order by its client ID only within one market")
      }

  private suspend fun read(credential: Credential.ApiKey, located: Located): Order? {
    val (market, parameter) = located
    suspend fun algo(by: Pair<String, String>) =
        algoOrder(credential, market, by)?.let { became(credential, market, it) }
    if (located.algo) return algo(parameter)
    val order =
        matched(credential, market, parameter) ?: return located.clientAlgoId?.let { algo(it) }
    // A client's ID that finds what an algo order became has found the algo order.
    val was =
        located.clientAlgoId?.let {
          fired.of(market.instrument.product(), market.symbol, order.orderId)
        }
    return was?.toOrder(market.instrument, order) ?: order.toOrder(market.instrument)
  }

  /** An order of the matching engine, or null when Binance has none. */
  private suspend fun matched(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      parameter: Pair<String, String>,
  ): BinanceOrder? {
    val product = market.instrument.product()
    return orNull {
      client
          .signedGet(
              credential,
              product,
              product.path("order"),
              listOf("symbol" to market.symbol, parameter))
          .read()
    }
  }

  /** An order of the algo service in [market]; the service is asked with no symbol. */
  private suspend fun algoOrder(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      parameter: Pair<String, String>,
  ): BinanceAlgoOrder? =
      algoOrder(credential, market.instrument.product(), parameter)?.takeIf {
        it.symbol == market.symbol
      }

  private suspend fun algoOrder(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      parameter: Pair<String, String>,
  ): BinanceAlgoOrder? =
      orNull {
            client
                .signedGet(credential, product, product.path("algoOrder"), listOf(parameter))
                .read<BinanceAlgoOrder>()
          }
          ?.also { fired.learn(product, it) }

  /** An algo order as the host's, with the order it became read where it has become one. */
  private suspend fun became(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      algo: BinanceAlgoOrder,
  ): Order =
      algo.toOrder(
          market.instrument,
          algo.becameOrderId?.let { matched(credential, market, "orderId" to it.toString()) })

  private suspend fun <T> orNull(read: suspend () -> T): T? =
      try {
        read()
      } catch (e: ExecutionHostException) {
        if (e.error.code == ErrorCodes.ORDER_NOT_FOUND) null else throw e
      }

  private companion object {
    val CLOSED_ORDER_CURSORS = ListingCursors("binance-closed-orders", size = 3)
    val FILL_CURSORS = ListingCursors("binance-fills", size = 3)

    /** The one kind of order the host uses the algo service for: one that waits for a trigger. */
    const val CONDITIONAL = "CONDITIONAL"

    /** How Binance may refuse a cancel of an algo order that is no longer waiting. */
    val REFUSALS =
        setOf(ErrorCodes.ORDER_NOT_FOUND, ErrorCodes.REJECTED, ErrorCodes.INVALID_REQUEST)
  }
}

/** A path of [product]'s API, under its version. */
internal fun BinanceProduct.path(vararg names: String): List<String> = listOf(version) + names

/** An answer of Binance's read as [T]; one that does not read as it is a failure of Binance's. */
internal inline fun <reified T> JsonElement.read(): T =
    try {
      BINANCE_JSON.decodeFromJsonElement<T>(this)
    } catch (e: SerializationException) {
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE, "A response from Binance cannot be read", cause = e)
    } catch (e: IllegalArgumentException) {
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE, "A response from Binance cannot be read", cause = e)
    }

private fun TimeBound?.words(): String =
    when (this) {
      null -> "all"
      is TimeBound.Before -> "before ${before.toEpochMilliseconds()}"
      is TimeBound.After -> "after ${after.toEpochMilliseconds()}"
    }

private fun FillsQuery.words(): String = (this as? FillsQuery.ByOrderId)?.orderId.orEmpty()

/** The size of an order with a trigger, which Binance takes in no other terms. */
private fun MarketSizing.quantity(): String =
    when (this) {
      is MarketSizing.Size -> size.toPlainString()
      // The market's rules have refused one sized in the quote asset before this.
      is MarketSizing.Notional ->
          throw binanceError(
              ErrorCodes.VALIDATION_FAILED,
              "On Binance, an order with a trigger must be sized in the base asset")
    }

/**
 * What a futures order says of the position it is for. A hedged account's order names the side of
 * the position, and Binance takes no reduce only with one: an order that closes a side can only
 * reduce it.
 */
private fun NewOrder.positionParameters(): List<Pair<String, String?>> =
    listOf(
        "positionSide" to positionSide(side, positionEffect),
        "reduceOnly" to reduceOnly.toString().takeIf { positionEffect == null })

/** The way a trigger is reached, which the market's rules hold an order to stating. */
private fun Trigger.stated() =
    condition
        ?: throw binanceError(
            ErrorCodes.VALIDATION_FAILED,
            "A trigger on an order you submit must state its condition")

/**
 * Binance has post only as an order type on spot and as a time in force on a futures API, so it
 * cannot be told an order is post only and also to fill at once or be cancelled. Such an order is
 * refused: it is never sent as one or the other.
 */
private fun requirePostOnlyRests(type: NewOrder.Type) {
  val (at, timeInForce, postOnly) =
      when (type) {
        is NewOrder.Limit -> Triple("order.limit", type.timeInForce, type.postOnly)
        is NewOrder.TriggerLimit -> Triple("order.trigger_limit", type.timeInForce, type.postOnly)
        is NewOrder.Market,
        is NewOrder.TriggerMarket -> return
      }
  if (postOnly && timeInForce != LimitOrderTif.GTC)
      throw ExecutionHostException(
          ExecutionError(
              code = ErrorCodes.VALIDATION_FAILED,
              message = "On Binance, a post only order must be good till cancelled",
              issues =
                  listOf(
                      ExecutionError.Issue(
                          "$at.post_only", "A post only order cannot be $timeInForce on Binance")),
          ))
}
