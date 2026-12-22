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
 */
class BinanceOrders(
    private val client: BinanceClientApi,
    private val markets: BinanceMarkets,
    private val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    private val clock: Clock = Clock.System,
) {

  /**
   * Places [order] exactly as it is stated, once it has passed the rules of its market. Spot
   * answers with the order as it stands once the matching engine has taken it, which is the answer.
   * A futures API's answer leaves out what an order traded at, so there the answer is what was
   * asked for under the ID Binance gave it, pending, and the order is read for the rest.
   */
  suspend fun submit(credential: Credential.ApiKey, order: NewOrder): Order {
    val market = markets.get(order.instrument)
    market.requireAccepts(order)
    val type = order.type
    requirePostOnlyRests(type)
    val product = order.instrument.product()
    val spot = product == BinanceProduct.spot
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
        parameters +=
            "quantity" to
                when (val sizing = type.sizing) {
                  is MarketSizing.Size -> sizing.size.toPlainString()
                  // The market's rules have refused one sized in the quote asset before this.
                  is MarketSizing.Notional ->
                      throw binanceError(
                          ErrorCodes.VALIDATION_FAILED,
                          "On Binance, an order with a trigger must be sized in the base asset")
                }
        parameters += "stopPrice" to type.trigger.price.toPlainString()
      }
    }
    if (!spot) {
      // A hedged account's order names the side of the position it is for, and Binance takes no
      // reduce only with one: an order that closes a side can only reduce it.
      parameters += "positionSide" to positionSide(order.side, order.positionEffect)
      if (order.positionEffect == null) parameters += "reduceOnly" to order.reduceOnly.toString()
    }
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
              is NewOrder.TriggerLimit ->
                  Order.TriggerLimit(
                      type.size, type.price, type.trigger, type.timeInForce, type.postOnly)
              is NewOrder.TriggerMarket ->
                  Order.TriggerMarket(type.sizing, type.trigger, type.timeInForce)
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
   * of an account at once. Those of an account are the open orders of each of the host's APIs.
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
            client
                .signedGet(
                    credential,
                    product,
                    product.path("openOrders"),
                    listOf("symbol" to market.symbol))
                .read<List<BinanceOrder>>()
                .map { it.toOrder(market.instrument) }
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
    suspend fun orders(from: Long?, to: Long?, limit: Int) =
        client
            .signedGet(
                credential,
                product,
                product.path("allOrders"),
                listOf(
                    "symbol" to market.symbol,
                    "startTime" to from?.toString(),
                    "endTime" to to?.toString(),
                    "limit" to limit.toString()))
            .read<List<BinanceOrder>>()
    fun List<BinanceOrder>.closed() =
        map { it.toOrder(instrument) }
            .filter { it.state.isClosed() }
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
      return Page(within.closed(), next.takeIf { within.size == rows.size })
    }
    val limit = if (product == BinanceProduct.coinm) COINM_ORDERS_PAGE else HISTORY_PAGE
    val kept = (now - BINANCE_FUTURES_RETENTION).toEpochMilliseconds()
    return pageOfWindows(
        CLOSED_ORDER_CURSORS, scope, cursor, newest, oldest = maxOf(after ?: kept, kept)) { from, to
          ->
          rowsBetween(from, to, limit) { start, end ->
                orders(start, end, limit).map { Dated(it, it.time ?: 0, it.orderId.toString()) }
              }
              .map { it.row }
              .closed()
        }
  }

  /**
   * The fills of one order or of one market, newest first. Binance lists the trades of a symbol and
   * has no listing of an account's, so there is none of every market. A market's are followed back
   * as its closed orders are.
   */
  suspend fun listFills(
      credential: Credential.ApiKey,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> {
    val (market, order) =
        when (query) {
          is FillsQuery.ByOrderId -> {
            val id =
                parseOrderId(query.orderId)
                    ?: throw ExecutionHostException(orderNotFound("order ${query.orderId}"))
            markets.named(id.instrument) to id.nativeId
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
            .map { it.toFill(market) }

    if (order != null) {
      // One order's trades are few: they are read from the first on, and are one page.
      requireNoCursor(cursor)
      if (!spot) {
        // A futures API lists trades within seven days, the last seven unless it is told which,
        // so an order's are asked for from when it was made to when it last changed.
        val native =
            try {
              client
                  .signedGet(
                      credential,
                      product,
                      product.path("order"),
                      listOf("symbol" to market.symbol, "orderId" to order))
                  .read<BinanceOrder>()
            } catch (e: ExecutionHostException) {
              // An order the account never had has no fills, as on spot.
              if (e.error.code == ErrorCodes.ORDER_NOT_FOUND) return Page(emptyList()) else throw e
            }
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
   */
  suspend fun cancel(credential: Credential.ApiKey, order: OrderIdentifier) {
    val (market, parameter) =
        located(order) ?: throw ExecutionHostException(orderNotFound(order.words()))
    val product = market.instrument.product()
    try {
      client.signedSend(
          BinanceSend.DELETE,
          credential,
          product,
          product.path("order"),
          listOf("symbol" to market.symbol, parameter))
    } catch (e: ExecutionHostException) {
      if (e.error.code != ErrorCodes.ORDER_NOT_FOUND) throw e
      val held = read(credential, market, parameter) ?: throw e
      if (!held.state.isClosed()) throw e
      throw ExecutionHostException(
          orderAlreadyClosed("order ${held.id}", held.state)
              .copy(nativeCode = e.error.nativeCode, nativeDescription = e.error.nativeDescription),
          e)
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
   * one whose market it cannot tell holds up no other. An API whose orders cannot be listed is a
   * cancel that failed, unless none can.
   */
  suspend fun cancelAll(credential: Credential.ApiKey, scope: OrdersScope) {
    when (scope) {
      is OrdersScope.ByInstrument ->
          cancelAllIn(
              credential, scope.instrument.product(), markets.named(scope.instrument).symbol)
      OrdersScope.Global -> {
        val listings =
            products.map { product ->
              product to
                  try {
                    Result.success(openIn(credential, product).map { it.symbol }.distinct())
                  } catch (e: ExecutionHostException) {
                    Result.failure(e)
                  }
            }
        if (listings.all { (_, symbols) -> symbols.isFailure })
            listings.firstOrNull()?.second?.getOrThrow()
        cancelEach(
            listings.flatMap { (product, symbols) ->
              symbols.fold(
                  onSuccess = {
                    it.map { symbol -> suspend { cancelAllIn(credential, product, symbol) } }
                  },
                  onFailure = { listOf(suspend { throw it }) })
            })
      }
    }
  }

  /** Spot refuses to cancel every order of a symbol that has none, which is nothing to cancel. */
  private suspend fun cancelAllIn(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String,
  ) {
    val spot = product == BinanceProduct.spot
    try {
      client.signedSend(
          BinanceSend.DELETE,
          credential,
          product,
          product.path(if (spot) "openOrders" else "allOpenOrders"),
          listOf("symbol" to symbol))
    } catch (e: ExecutionHostException) {
      if (e.error.code != ErrorCodes.ORDER_NOT_FOUND) throw e
    }
  }

  /**
   * Every open order of the account, on each of the host's APIs, but those the host leaves out. A
   * futures order that waits for a trigger is in Binance's algo service, which has a listing of its
   * own that the host does not read, so it is not among them.
   */
  internal suspend fun openOrders(credential: Credential.ApiKey): List<Order> =
      BinanceProduct.entries
          .filter { it in products }
          .flatMap { product ->
            openIn(credential, product).mapNotNull { order ->
              markets.named(product, order.symbol)?.let { order.toOrder(it.instrument) }
            }
          }

  private suspend fun openIn(
      credential: Credential.ApiKey,
      product: BinanceProduct,
  ): List<BinanceOrder> =
      client.signedGet(credential, product, product.path("openOrders"), emptyList()).read()

  private suspend fun find(credential: Credential.ApiKey, order: OrderIdentifier): Order? {
    val (market, parameter) = located(order) ?: return null
    return read(credential, market, parameter)
  }

  /**
   * The market an order is in and what Binance is asked for it by, or null for an ID that is none
   * of this host's. A client's ID is found only with its market, which the capabilities say.
   */
  private fun located(order: OrderIdentifier): Pair<NamedSymbol, Pair<String, String>>? =
      when (order) {
        is OrderIdentifier.ById ->
            parseOrderId(order.orderId)?.let {
              markets.named(it.instrument) to ("orderId" to it.nativeId)
            }
        is OrderIdentifier.ByClientOrderIdForInstrument ->
            markets.named(order.instrument) to ("origClientOrderId" to order.clientOrderId)
        is OrderIdentifier.ByClientOrderId ->
            throw binanceError(
                ErrorCodes.NOT_SUPPORTED,
                "Binance finds an order by its client ID only within one market")
      }

  private suspend fun read(
      credential: Credential.ApiKey,
      market: NamedSymbol,
      parameter: Pair<String, String>,
  ): Order? {
    val product = market.instrument.product()
    return try {
      client
          .signedGet(
              credential,
              product,
              product.path("order"),
              listOf("symbol" to market.symbol, parameter))
          .read<BinanceOrder>()
          .toOrder(market.instrument)
    } catch (e: ExecutionHostException) {
      if (e.error.code == ErrorCodes.ORDER_NOT_FOUND) null else throw e
    }
  }

  private companion object {
    val CLOSED_ORDER_CURSORS = ListingCursors("binance-closed-orders", size = 3)
    val FILL_CURSORS = ListingCursors("binance-fills", size = 3)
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
