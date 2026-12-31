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

/** The most orders and trades spot and USDⓈ-M list in one answer; COIN-M lists fewer orders. */
private const val HISTORY_PAGE = 1000
private const val COINM_ORDERS_PAGE = 100

/**
 * How often, and how far apart, an algo order whose trigger is reached is read until Binance says
 * what it became.
 */
private const val SETTLING_READS = 5
private val SETTLING_PAUSE = 200.milliseconds

/** How long after an order is made Binance is taken to have said what it was before. */
private val NAMED_WITHIN = 1.minutes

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
    fired.learnOrdinary(product, market.symbol, placed.orderId)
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
            val algo = openAlgoIn(credential, product, market.symbol)
            openAs(credential, product, algo, openIn(credential, product, market.symbol)) { market }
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
      // A listing bounded from a time on ends at the first order made before it.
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
   * matching engine, that order is cancelled. A client's ID is the matching engine's order first,
   * and the algo service's where the matching engine has no open order of that ID, as it is when an
   * order is read.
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
      // Binance may not have shown the algo order until now, or may not show it yet.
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
        // The algo service is read first, so that an order is in one listing or the other even
        // when its trigger is reached between the two.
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
   * Every open order of the account, on each of the host's APIs, but those the host leaves out. An
   * order that waits for a trigger is among them, and so is what it became. [waiting] is given each
   * order the algo services hold.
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
   * The order of [product]'s algo service numbered [algoId], or null when it has none. One whose
   * trigger is reached is read until Binance says what it became, for a second at most. [isFired]
   * says that the trigger is known to be reached, whether or not the service says so yet.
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
   * The algo order that [read] finds. Binance can answer that an order it has just taken does not
   * exist, so one that is not found is read again, for a second at most.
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

  /** The order of [product]'s matching engine numbered [orderId], or null when it has none. */
  internal suspend fun engineOrder(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
      orderId: Long,
  ): BinanceOrder? = matched(credential, product, symbol, "orderId" to orderId.toString())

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
   * Cancels an order of the algo service, or the order it became. The service finds an order by its
   * number alone, so the order is read first, to hold it to the market its ID names and to tell
   * which of the two there is to cancel. Its trigger can be reached before the cancel, which the
   * service then refuses, so the order is followed until Binance says what it became. When Binance
   * does not say so in time the cancel fails, and says that the order stands.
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
   * What a cancel that Binance refused with [refusal] failed for, once the order is read. An order
   * that is still open is not said to be missing, whatever the refusal says.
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
   * What cancels every open order of a symbol. The orders that wait for a trigger are cancelled
   * before those in the matching engine, so one whose trigger is reached meanwhile is cancelled
   * there. One that is on its way from the one to the other as they are cancelled is followed.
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

  /** Cancels what each algo order of a symbol whose trigger has been reached becomes. */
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
   * under the ID it was placed with. [algo] was read before [orders], so an order whose trigger was
   * reached between the two can be in both, and is never in neither. What an order in the matching
   * engine was is looked up where the host does not know it, and an algo order that turns out to
   * have become one of [orders] is that one.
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
   * Finds what each of [unknown], orders of [symbol] in the matching engine, was, and answers with
   * the algo orders read for it. Those made in the last seven days are listed at once; of older
   * ones, and of those on their way to the matching engine, only the ones in [waiting] can be
   * found. An order that none became is remembered as that, once it is old enough for Binance to
   * have said.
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
   * The algo order that [order] was, with the time it was placed, or null when the host knows of
   * none.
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

  /** The algo orders of [symbol] made from [from] to [to], which are at most a window apart. */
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
    val itself = order.toOrder(market.instrument)
    val clientAlgoId = located.clientAlgoId ?: return itself
    return byClientId(credential, market, order, itself, clientAlgoId)
  }

  /**
   * The order a client's ID is of on a futures API, when the matching engine has [order] of that
   * ID. It is that order while it is open. Binance lets the ID of a closed order be used again, so
   * once it is closed, an order of the algo service's with the ID is the one if it is open, or if
   * it is the later of the two. An order that a trigger made is the algo order it was.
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

  /** An order of the matching engine, or null when Binance has none. */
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
          ?.let { fired.learn(product, it) }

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

/** The most orders a futures API lists in one answer. */
private fun BinanceProduct.ordersPage(): Int =
    if (this == BinanceProduct.coinm) COINM_ORDERS_PAGE else HISTORY_PAGE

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
