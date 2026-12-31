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
import io.plurex.sdk.provider.binance.client.BinanceAlgoStatus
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * The most orders or trades that spot and USDⓈ-M return in one response. COIN-M returns fewer
 * orders.
 */
private const val HISTORY_PAGE = 1000
private const val COINM_ORDERS_PAGE = 100

/**
 * How many times an algo order is read after its trigger is reached, until Binance says which order
 * it became, and the pause between reads.
 */
private const val SETTLING_READS = 5
private val SETTLING_PAUSE = 200.milliseconds

/**
 * How long after an order is created Binance is expected to have said whether it came from an algo
 * order.
 */
private val NAMED_WITHIN = 1.minutes

/**
 * The most pages of one order's trades that are read. No order should have more trades than this.
 */
private const val MOST_PAGES_OF_ONE_ORDER = 20

/**
 * Places, cancels and lists an account's orders on Binance, and lists its fills. Binance can find
 * an order only within its symbol. An order's ID therefore contains the market's name and Binance's
 * own number ([toOrderId]), and an ID in any other form matches no order. For the same reason,
 * every listing except the open orders covers only one market.
 *
 * On futures, an order with a trigger is held by Binance's algo service. The service has its own
 * order numbers, so the order's ID shows that it belongs there ([toAlgoOrderId]). When the trigger
 * is reached, the service places an order in the matching engine, and that order has a different
 * number. The host treats the two as one order, under the ID it was placed with. That ID can be
 * used to read the order, to cancel it and to list its fills, both before and after the trigger.
 */
class BinanceOrders(
    private val client: BinanceClientApi,
    private val markets: BinanceMarkets,
    private val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    private val clock: Clock = Clock.System,
) {
  /**
   * The known links from algo orders to the orders they became. The host's listings and its stream
   * share them.
   */
  internal val fired = BinanceFiredOrders()

  /**
   * Places [order] exactly as given, after checking it against the rules of its market.
   *
   * Spot responds after the matching engine has accepted the order, and that response is returned.
   * A futures API's response does not include the average price. For futures, this therefore
   * returns the order as requested, with Binance's ID and the pending state, and the caller reads
   * the order for the rest. For an order with a trigger on futures, the algo service's response is
   * returned.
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
    fired.learnOrdinary(product, market.symbol, placed.orderId)
    // A futures API returns the time that it accepted the order as the time of the last change.
    // This is also the creation time. If Binance sends no time, only the creation time falls back
    // to the local clock.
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

  /** Reads each order with a separate request, because Binance reads one at a time. */
  suspend fun getSeveral(credential: Credential.ApiKey, orders: OrderIdentifiers): List<Order> =
      orders.each().mapNotNull { (_, order) -> find(credential, order) }

  /**
   * The open orders, newest first, in a single page. Binance returns every open order of a symbol
   * or of an account at once. For an account, the orders of all the host's APIs are combined. For a
   * futures API, they include the orders in the matching engine and those that the algo service
   * holds.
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
            val algo = openAlgoIn(credential, product, market.symbol)
            openAs(credential, product, algo, openIn(credential, product, market.symbol)) { market }
          }
        }
    return Page(open.filterNot { it.state.isClosed() }.sortedByDescending { it.createdAt })
  }

  /**
   * The closed orders of one market, newest first by creation time. Binance's order history is also
   * searched by creation time, so the time bounds of the query apply to it. Binance lists orders by
   * symbol only, so closed orders cannot be listed for the whole account.
   *
   * Spot returns the newest orders created before a given time. Its history is therefore read back
   * one page at a time, for as long as Binance keeps it. A futures API accepts a window of at most
   * seven days. Its history is therefore read back one window at a time, for the ninety days that
   * Binance keeps an order.
   *
   * An algo order that closed before its trigger was reached is listed by the time it was placed.
   * An algo order that became an order is listed once. If both were created in the same window, it
   * is listed under its own ID. If not, it is listed under the ID of the order it became, in that
   * order's window. This way, a listing with a start time does not miss an algo order that was
   * placed before that time and triggered after it.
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
    suspend fun orders(from: Long?, to: Long?, limit: Int): List<BinanceOrder> =
        rows(credential, product, "allOrders", market.symbol, from, to, limit).read()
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
      // If the listing has a start time, it ends at the first order created before that time.
      val within = rows.filter { after == null || (it.time ?: 0) >= after }
      return Page(
          within.map { it.toOrder(instrument) }.closed(), next.takeIf { within.size == rows.size })
    }
    val limit = product.ordersPage()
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
              algoMade(credential, product, market.symbol, from, to).filter {
                (it.createTime ?: 0) in from..to
              }
          val became = algo.mapNotNull { row -> row.becameOrderId?.let { it to row } }.toMap()
          val unfired = algo.filter { it.becameOrderId == null }.map { it.toOrder(instrument) }
          (made.map { became[it.orderId]?.toOrder(instrument, it) ?: it.toOrder(instrument) } +
                  unfired)
              .closed()
        }
  }

  /**
   * The fills of one order or of one market, newest first. Binance lists trades by symbol only, so
   * fills cannot be listed for the whole account. The fills of a market are read back in the same
   * way as its closed orders.
   *
   * The fills of an algo order are those of the order it became, and they carry the algo order's
   * ID. In the listing of a market, a fill has the ID of the order in the matching engine.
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
      // One order has few trades, so they are read from the first one and returned as a single
      // page.
      requireNoCursor(cursor)
      if (!spot) {
        // A futures API lists trades within a window of seven days, which is the last seven days by
        // default. The order's trades are therefore read from its creation time to its last change.
        val native =
            // An order that the account never had has no fills, as on spot.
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
   * Cancels one order. Binance gives the same error for an order that has closed and for one that
   * never existed. If the order is not found, it is therefore read to find out which it is. If that
   * read fails, its error is thrown. The caller is never told that an order does not exist when the
   * host could not check.
   *
   * An order in the algo service is cancelled there. If it has already become an order in the
   * matching engine, that order is cancelled instead. A client order ID is tried in the matching
   * engine first. If no open order there has that ID, the algo service is tried. Orders are read in
   * the same way.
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
      val held = read(credential, located)
      // Binance may only now be showing the algo order, or may not be showing it yet.
      val algoId =
          if (held != null)
              held.takeIf { !it.state.isClosed() }?.let { parseOrderId(it.id)?.algoId() }
          else
              located.clientAlgoId?.let { byClient ->
                shown { algoOrder(credential, market, byClient) }?.algoId
              }
      if (algoId != null) return cancelAlgo(credential, market, "algoId" to algoId.toString())
      throw closedOr(e, held)
    }
  }

  /** Cancels each order separately. Returns one result for each identifier, in the order given. */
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
   * Cancels every open order of a market or of the whole account. Binance can cancel all orders of
   * one symbol in a single request, but not all orders of an account. For an account, each symbol
   * with open orders is therefore cancelled in turn.
   *
   * This uses Binance's own symbols. It therefore also cancels orders that the host leaves out of
   * its listings, and an unknown symbol does not stop the others from being cancelled. If one
   * listing of open orders cannot be read, that counts as a failed cancel. If none can be read, the
   * first error is thrown.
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
        // The algo service is read first. An order whose trigger is reached between the two reads
        // then still appears in at least one of them.
        val listings =
            products.flatMap { product ->
              listOfNotNull(
                  (product to listing { openAlgoIn(credential, product).map { it.symbol } })
                      .takeIf { product != BinanceProduct.spot },
                  product to listing { openIn(credential, product).map { it.symbol } })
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
   * Every open order of the account on each of the host's APIs, except those that the host leaves
   * out. This includes orders that are waiting for a trigger and the orders that they became.
   * [waiting] is called with each order that the algo services list as open.
   */
  internal suspend fun openOrders(
      credential: Credential.ApiKey,
      waiting: (BinanceProduct, BinanceAlgoOrder) -> Unit = { _, _ -> },
  ): List<Order> =
      BinanceProduct.entries
          .filter { it in products }
          .flatMap { product ->
            val algo = openAlgoIn(credential, product)
            algo.forEach { waiting(product, it) }
            openAs(credential, product, algo, openIn(credential, product)) { symbol ->
              markets.named(product, symbol)
            }
          }

  /**
   * The order numbered [algoId] in [product]'s algo service, or null if there is none. If its
   * trigger has been reached, it is read again until Binance says which order it became, for up to
   * a second. [isFired] means that the trigger is known to have been reached, even if the service
   * does not say so yet.
   */
  internal suspend fun settled(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      algoId: Long,
      isFired: Boolean = false,
  ): BinanceAlgoOrder? {
    var algo = algoOrder(credential, product, "algoId" to algoId.toString())
    repeat(SETTLING_READS) {
      val now = algo ?: return null
      val settling =
          now.algoStatus == BinanceAlgoStatus.TRIGGERING ||
              (isFired && now.algoStatus == BinanceAlgoStatus.NEW)
      if (now.becameOrderId != null || !settling) return now
      delay(SETTLING_PAUSE)
      algo = algoOrder(credential, product, "algoId" to algoId.toString())
    }
    return algo
  }

  /**
   * The algo order that [read] finds. For a short time after Binance accepts an order, it can say
   * that the order does not exist. If it is not found, it is therefore read again, for up to a
   * second.
   */
  private suspend fun shown(read: suspend () -> BinanceAlgoOrder?): BinanceAlgoOrder? {
    repeat(SETTLING_READS) {
      read()?.let {
        return it
      }
      delay(SETTLING_PAUSE)
    }
    return read()
  }

  /** The order numbered [orderId] in [product]'s matching engine, or null if there is none. */
  internal suspend fun engineOrder(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
      orderId: Long,
  ): BinanceOrder? = matched(credential, product, symbol, "orderId" to orderId.toString())

  /**
   * Places a futures order with a trigger through the algo service, and returns the order from the
   * service's response.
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
        .let { fired.learn(product, it) }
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
   * Cancels an order in the algo service, or the order that it became. The service finds an order
   * by its number alone. The order is therefore read first, to check that it belongs to the market
   * in its ID and to see which of the two must be cancelled.
   *
   * If the trigger is reached before the cancel arrives, the service refuses the cancel. The order
   * is then read until Binance says which order it became, and that order is cancelled. If Binance
   * does not say in time, the cancel fails with an error that says that the order is still open.
   */
  private suspend fun cancelAlgo(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      parameter: Pair<String, String>,
  ) {
    val product = market.instrument.product()
    val missing = { ExecutionHostException(orderNotFound("order ${parameter.second}")) }
    suspend fun cancelBecame(orderId: Long, algo: BinanceAlgoOrder) {
      try {
        cancelMatched(credential, market, "orderId" to orderId.toString())
      } catch (e: ExecutionHostException) {
        if (e.error.code != ErrorCodes.ORDER_NOT_FOUND) throw e
        throw closedOr(e, became(credential, market, algo))
      }
    }

    var algo = shown { algoOrder(credential, market, parameter) } ?: throw missing()
    val name = "order ${algo.algoId.toAlgoOrderId(market.instrument)}"
    var refusal: ExecutionHostException? = null
    if (algo.algoStatus == BinanceAlgoStatus.NEW) {
      try {
        client.signedSend(
            BinanceSend.DELETE,
            credential,
            product,
            product.path("algoOrder"),
            listOf("algoId" to algo.algoId.toString()))
        return
      } catch (e: ExecutionHostException) {
        if (e.error.code !in REFUSALS) throw e
        refusal = e
      }
    }
    if (algo.becameOrderId == null)
        algo = settled(credential, product, algo.algoId) ?: throw missing()
    algo.becameOrderId?.let {
      return cancelBecame(it, algo)
    }
    val held = algo.toOrder(market.instrument)
    if (refusal != null) throw closedOr(refusal, held)
    if (held.state.isClosed()) throw ExecutionHostException(orderAlreadyClosed(name, held.state))
    throw binanceError(ErrorCodes.UNAVAILABLE, stands(name))
  }

  /**
   * The error for a cancel that Binance refused with [refusal], after the order has been read as
   * [held]. If the order is still open, the error never says that it does not exist, even if the
   * refusal did.
   */
  private fun closedOr(refusal: ExecutionHostException, held: Order?): ExecutionHostException {
    val error =
        when {
          held == null -> return refusal
          held.state.isClosed() -> orderAlreadyClosed("order ${held.id}", held.state)
          refusal.error.code != ErrorCodes.ORDER_NOT_FOUND -> return refusal
          else -> ExecutionError(ErrorCodes.UNAVAILABLE, stands("order ${held.id}"))
        }
    return ExecutionHostException(
        error.copy(
            nativeCode = refusal.error.nativeCode,
            nativeDescription = refusal.error.nativeDescription),
        refusal)
  }

  private fun stands(order: String) =
      "Binance did not cancel $order, which is still open. Cancel it again"

  /**
   * The requests that cancel every open order of a symbol. Orders waiting for a trigger are
   * cancelled before those in the matching engine. If a trigger is reached in between, the order is
   * then cancelled in the matching engine. An order that is still moving from one to the other is
   * followed and cancelled by [cancelFiring].
   */
  private fun cancelsIn(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
  ): List<suspend () -> Unit> {
    if (product == BinanceProduct.spot)
        return listOf(suspend { cancelListing(credential, product, "openOrders", symbol) })
    return listOf(
        suspend { cancelListing(credential, product, "algoOpenOrders", symbol) },
        suspend {
          cancelListing(credential, product, "allOpenOrders", symbol)
          cancelFiring(credential, product, symbol)
        })
  }

  /**
   * Cancels the matching engine order of each algo order of a symbol whose trigger has been
   * reached.
   */
  private suspend fun cancelFiring(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
  ) {
    for (listed in openAlgoIn(credential, product, symbol)) {
      if (listed.algoStatus == BinanceAlgoStatus.NEW) continue
      val algo = settled(credential, product, listed.algoId) ?: continue
      val became = algo.becameOrderId
      if (became == null) {
        if (algo.algoStatus == BinanceAlgoStatus.TRIGGERING)
            throw binanceError(ErrorCodes.UNAVAILABLE, stands("algo order ${algo.algoId}"))
        continue
      }
      try {
        client.signedSend(
            BinanceSend.DELETE,
            credential,
            product,
            product.path("order"),
            listOf("symbol" to symbol, "orderId" to became.toString()))
      } catch (e: ExecutionHostException) {
        if (e.error.code != ErrorCodes.ORDER_NOT_FOUND) throw e
      }
    }
  }

  /**
   * Cancels every open order in one listing. Spot returns an error if the symbol has no open
   * orders, and that error is ignored.
   */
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

  /**
   * The conditional orders that the algo service lists as open. Spot has no algo service, so its
   * list is empty.
   */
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
   * Converts the open orders of one API to the host's orders, with each order listed once. An order
   * that came from an algo order has the ID that it was placed with.
   *
   * [algo] must be read before [orders]. An order whose trigger is reached between the two reads
   * can then appear in both, but is never missing from both. If the host does not know whether an
   * order in the matching engine came from an algo order, it looks this up. An algo order that
   * became one of [orders] is listed only as that order.
   */
  private suspend fun openAs(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      algo: List<BinanceAlgoOrder>,
      orders: List<BinanceOrder>,
      named: suspend (symbol: String) -> NamedSymbol?,
  ): List<Order> {
    algo.forEach { fired.learn(product, it) }
    val latest = algo.associateBy { it.symbol to it.algoId }.toMutableMap()
    if (product != BinanceProduct.spot)
        orders
            .filter { fired.isUnknown(product, it.symbol, it.orderId) && named(it.symbol) != null }
            .groupBy { it.symbol }
            .forEach { (symbol, unknown) ->
              lookUp(credential, product, symbol, unknown, algo.filter { it.symbol == symbol })
                  .forEach { row ->
                    val key = row.symbol to row.algoId
                    if (key in latest) latest[key] = row
                  }
            }
    val listed = mutableSetOf<Pair<String, Long>>()
    val matched =
        orders.mapNotNull { order ->
          val market = named(order.symbol) ?: return@mapNotNull null
          val was = firedAs(credential, product, order)
          if (was != null) listed += was.symbol to was.algoId
          was?.toOrder(market.instrument, order) ?: order.toOrder(market.instrument)
        }
    val held =
        latest
            .filterKeys { it !in listed }
            .values
            .mapNotNull { row -> named(row.symbol)?.let { became(credential, it, row) } }
    return matched + held
  }

  /**
   * Finds which algo order, if any, each of [unknown] came from. These are orders of [symbol] in
   * the matching engine. Returns the algo orders that were read to find out.
   *
   * Algo orders created in the last seven days are read with one listing. An older one can be found
   * only if it is in [waiting]. Those still on their way to the matching engine are read again one
   * at a time. If an order came from no algo order, that is remembered, but only once the order is
   * old enough for Binance to have given the link.
   */
  private suspend fun lookUp(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
      unknown: List<BinanceOrder>,
      waiting: List<BinanceAlgoOrder>,
  ): List<BinanceAlgoOrder> {
    val now = clock.now().toEpochMilliseconds()
    val from = now - BINANCE_FUTURES_WINDOW.inWholeMilliseconds + 1
    val read = algoMade(credential, product, symbol, from, now).toMutableList()
    val settledSince = read.filter { it.algoStatus != BinanceAlgoStatus.TRIGGERING }
    val seen = settledSince.map { it.algoId }.toSet()
    val unread = (waiting + read).distinctBy { it.algoId }.filter { it.algoId !in seen }
    for (order in unknown) {
      if (!fired.isUnknown(product, symbol, order.orderId)) continue
      for (algo in unread.filter { it.couldBecome(order) }) {
        settled(credential, product, algo.algoId)?.let { read += it }
      }
      val old = now - (order.time ?: now) > NAMED_WITHIN.inWholeMilliseconds
      if (old && fired.isUnknown(product, symbol, order.orderId))
          fired.learnOrdinary(product, symbol, order.orderId)
    }
    return read
  }

  /**
   * The algo order that became [order], with the time that it was placed, or null if the host does
   * not know of one.
   */
  private suspend fun firedAs(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      order: BinanceOrder,
  ): BinanceAlgoOrder? {
    val was = fired.of(product, order.symbol, order.orderId) ?: return null
    if (was.createTime != null) return was
    return algoOrder(credential, product, "algoId" to was.algoId.toString()) ?: was
  }

  /**
   * The algo orders of [symbol] created from [from] to [to]. The two times must be at most one
   * window apart.
   */
  private suspend fun algoMade(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
      from: Long,
      to: Long,
  ): List<BinanceAlgoOrder> {
    val limit = product.ordersPage()
    return rowsBetween(from, to, limit) { start, end ->
          rows(credential, product, "allAlgoOrders", symbol, start, end, limit)
              .read<List<BinanceAlgoOrder>>()
              .map { Dated(it, it.createTime ?: 0, it.algoId.toString()) }
        }
        .map { fired.learn(product, it.row) }
  }

  private suspend fun rows(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      listing: String,
      symbol: String,
      from: Long?,
      to: Long?,
      limit: Int,
  ): JsonElement =
      client.signedGet(
          credential,
          product,
          product.path(listing),
          listOf(
              "symbol" to symbol,
              "startTime" to from?.toString(),
              "endTime" to to?.toString(),
              "limit" to limit.toString()))

  private suspend fun find(credential: Credential.ApiKey, order: OrderIdentifier): Order? =
      located(order)?.let { read(credential, it) }

  /** Where to look for an order: its market, and the parameter that identifies it in a request. */
  private data class Located(
      val market: NamedSymbol,
      val parameter: Pair<String, String>,
      /** Whether [parameter] is for the algo service. */
      val algo: Boolean = false,
      /** The parameter for the algo service, used if the matching engine has no such order. */
      val clientAlgoId: Pair<String, String>? = null,
  )

  /**
   * Where to look for an order, or null if this host could not have created the ID. A client order
   * ID can be found only within its market, as the capabilities declare. On a futures API, it may
   * belong to either the matching engine or the algo service.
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
    val itself = order.toOrder(market.instrument)
    val clientAlgoId = located.clientAlgoId ?: return itself
    return byClientId(credential, market, order, itself, clientAlgoId)
  }

  /**
   * Finds the order that a client order ID refers to on a futures API, when the matching engine has
   * [order] with that ID.
   *
   * If [order] is open, it is the result. Binance allows the ID of a closed order to be used again.
   * If [order] is closed, an algo order with the same ID is therefore the result if it is open or
   * was created later. If [order] came from an algo order, the result has the algo order's ID.
   */
  private suspend fun byClientId(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      order: BinanceOrder,
      itself: Order,
      clientAlgoId: Pair<String, String>,
  ): Order {
    val product = market.instrument.product()
    val was = firedAs(credential, product, order)
    val found = was?.toOrder(market.instrument, order) ?: itself
    val known = was != null || !fired.isUnknown(product, market.symbol, order.orderId)
    if (!found.state.isClosed() && known) return found
    val algo = algoOrder(credential, market, clientAlgoId) ?: return found
    if (algo.becameOrderId == order.orderId) return algo.toOrder(market.instrument, order)
    if (!found.state.isClosed()) return found
    val other = became(credential, market, algo)
    return if (!other.state.isClosed() || other.createdAt > found.createdAt) other else found
  }

  /** An order in the matching engine, or null if Binance has none. */
  private suspend fun matched(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      parameter: Pair<String, String>,
  ): BinanceOrder? = matched(credential, market.instrument.product(), market.symbol, parameter)

  private suspend fun matched(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
      parameter: Pair<String, String>,
  ): BinanceOrder? = orNull {
    client
        .signedGet(
            credential, product, product.path("order"), listOf("symbol" to symbol, parameter))
        .read()
  }

  /**
   * An order in the algo service, or null if it does not belong to [market]. The service does not
   * take a symbol, so the symbol is checked here.
   */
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
          ?.let { fired.learn(product, it) }

  /**
   * Converts an algo order to the host's order. If it has become an order in the matching engine,
   * that order is read as well.
   */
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

    /** The only type of algo order that the host uses: one that waits for a trigger. */
    const val CONDITIONAL = "CONDITIONAL"

    /**
     * The errors with which Binance may refuse to cancel an algo order that is no longer waiting.
     */
    val REFUSALS =
        setOf(ErrorCodes.ORDER_NOT_FOUND, ErrorCodes.REJECTED, ErrorCodes.INVALID_REQUEST)
  }
}

/** The most orders that a futures API returns in one response. */
private fun BinanceProduct.ordersPage(): Int =
    if (this == BinanceProduct.coinm) COINM_ORDERS_PAGE else HISTORY_PAGE

/** A path under this product's API, starting with its version. */
internal fun BinanceProduct.path(vararg names: String): List<String> = listOf(version) + names

/**
 * Reads a response from Binance as [T]. If it cannot be read, the error is reported as a failure of
 * Binance.
 */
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

/**
 * The size of an order with a trigger. Binance accepts only a size in the base asset for these.
 */
private fun MarketSizing.quantity(): String =
    when (this) {
      is MarketSizing.Size -> size.toPlainString()
      // The market's rules have already refused an order sized in the quote asset.
      is MarketSizing.Notional ->
          throw binanceError(
              ErrorCodes.VALIDATION_FAILED,
              "On Binance, an order with a trigger must be sized in the base asset")
    }

/**
 * The parameters of a futures order that describe its position. An order on a hedged account names
 * the side of the position. Binance does not accept reduce only together with a side, because an
 * order that closes a side can only reduce it.
 */
private fun NewOrder.positionParameters(): List<Pair<String, String?>> =
    listOf(
        "positionSide" to positionSide(side, positionEffect),
        "reduceOnly" to reduceOnly.toString().takeIf { positionEffect == null })

/** The direction in which a trigger is reached. The market's rules require an order to give it. */
private fun Trigger.stated() =
    condition
        ?: throw binanceError(
            ErrorCodes.VALIDATION_FAILED,
            "A trigger on an order you submit must state its condition")

/**
 * Post only is an order type on spot and a time in force on futures. An order therefore cannot be
 * both post only and immediate or cancel, or both post only and fill or kill. Such an order is
 * refused here, so that it is never sent with only one of the two.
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
