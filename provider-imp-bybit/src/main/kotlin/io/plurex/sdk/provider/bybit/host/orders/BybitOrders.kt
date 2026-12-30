package io.plurex.sdk.provider.bybit.host.orders

import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Fill
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderOrigin
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.TimeBound
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.cancelEach
import io.plurex.sdk.execution.each
import io.plurex.sdk.execution.inOrderGiven
import io.plurex.sdk.execution.isClosed
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.notACursor
import io.plurex.sdk.execution.orderAlreadyClosed
import io.plurex.sdk.execution.orderNotFound
import io.plurex.sdk.execution.requireAccepts
import io.plurex.sdk.execution.words
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5BatchCancelOrderItem
import io.plurex.sdk.provider.bybit.client.BybitV5BatchCancelOrderRequest
import io.plurex.sdk.provider.bybit.client.BybitV5BatchRetExtInfoItem
import io.plurex.sdk.provider.bybit.client.BybitV5CancelAllOrders
import io.plurex.sdk.provider.bybit.client.BybitV5CancelOrder
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.BybitV5Execution
import io.plurex.sdk.provider.bybit.client.BybitV5MarketUnit
import io.plurex.sdk.provider.bybit.client.BybitV5NewOrder
import io.plurex.sdk.provider.bybit.client.BybitV5Order
import io.plurex.sdk.provider.bybit.client.BybitV5OrderFilter
import io.plurex.sdk.provider.bybit.client.BybitV5OrderStatus
import io.plurex.sdk.provider.bybit.client.BybitV5OrderType
import io.plurex.sdk.provider.bybit.client.BybitV5TimeInForce
import io.plurex.sdk.provider.bybit.client.BybitV5TriggerBy
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.client.bybitRetCodeError
import io.plurex.sdk.provider.bybit.client.instrumentsCovering
import io.plurex.sdk.provider.bybit.client.instrumentsDescribed
import io.plurex.sdk.provider.bybit.host.HISTORY_RETENTION
import io.plurex.sdk.provider.bybit.host.HISTORY_WINDOW
import io.plurex.sdk.provider.bybit.host.decodeCursor
import io.plurex.sdk.provider.bybit.host.encodeCursor
import io.plurex.sdk.provider.bybit.host.waitingOutRateLimit
import io.plurex.sdk.provider.bybit.host.walkWindows
import io.plurex.sdk.provider.bybit.toBybitSymbol
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable

private const val OPEN_ORDER_PAGE_SIZE = 50
private const val FILL_PAGE_SIZE = 100
private const val BATCH_CANCEL_SIZE = 10
private const val CLOSED_ORDER_PAGE_SIZE = 50

/** The statuses of an order that closed with nothing traded, which Bybit lists only by name. */
private val UNTRADED_STATUSES =
    listOf(
        BybitV5OrderStatus.Cancelled, BybitV5OrderStatus.Rejected, BybitV5OrderStatus.Deactivated)

/** How far back Bybit is asked by status: just under the 7 days past which it refuses. */
private val UNTRADED_REACH = 7.days - 1.minutes
private const val MAX_PAGES_PER_INSTANT = 20

/** How long a new order is given to appear among the open orders before it is looked up alone. */
private val OPEN_ORDER_SETTLE = 300.milliseconds

private val EVERY_CATEGORY =
    listOf(BybitProductType.spot, BybitProductType.linear, BybitProductType.inverse)

/**
 * Bybit answers an orderLinkId lookup for either derivatives category with orders of both, ignoring
 * category, settleCoin and symbol, so one derivatives query covers linear and inverse.
 */
private val CLIENT_ID_LOOKUP_CATEGORIES = listOf(BybitProductType.linear, BybitProductType.spot)

/**
 * An account's orders and fills on Bybit. An order's ID is the market's name and Bybit's own ID
 * ([toOrderId]), and one that does not read as that is the ID of no order.
 */
class BybitOrders(
    private val client: BybitV5ClientApi,
    private val markets: MarketCatalogue,
    private val clock: Clock = Clock.System,
) {

  /**
   * Places [order] exactly as it is stated, once it has passed the rules of its market. The answer
   * is the order as Bybit accepted it, which is its ID and no more: what was asked for, pending,
   * with nothing traded, and none of the options Bybit has not yet reported. Bybit's answer carries
   * no time, so the order has no time of its last change.
   */
  suspend fun submit(credential: Credential.ApiKey, order: NewOrder): Order {
    val instrument = order.instrument
    markets.get(instrument).requireAccepts(order)
    val type = order.type
    requirePostOnlyRests(type)
    val category = instrument.category()
    val isSpot = category == BybitProductType.spot
    val terms =
        BybitV5NewOrder(
            category = category,
            symbol = instrument.toBybitSymbol(),
            side = order.side.toBybitSide(),
            orderType = BybitV5OrderType.Limit,
            qty = BigDecimal.ZERO,
            orderLinkId = order.clientOrderId,
            // Spot has neither: its markets offer no reduce only and no position effect.
            reduce_only = if (isSpot) null else order.reduceOnly,
            positionIdx = if (isSpot) null else positionIdx(order.side, order.positionEffect),
        )
    val request =
        when (type) {
          is NewOrder.Limit -> terms.limit(type.size, type.price, type.timeInForce, type.postOnly)
          is NewOrder.Market -> terms.market(type.sizing, type.timeInForce)
          is NewOrder.TriggerLimit ->
              terms
                  .limit(type.size, type.price, type.timeInForce, type.postOnly)
                  .triggered(type.trigger)
          is NewOrder.TriggerMarket ->
              terms.market(type.sizing, type.timeInForce).triggered(type.trigger)
        }
    val response = client.placeOrder(credential, request)
    return Order(
        id = response.orderId.toOrderId(instrument),
        createdAt = clock.now(),
        side = order.side,
        instrument = instrument,
        state = OrderState.PENDING,
        sizeTraded = BigDecimal.ZERO,
        clientOrderId = order.clientOrderId,
        origin = OrderOrigin.User,
        type =
            when (type) {
              is NewOrder.Limit -> Order.Limit(type.size, type.price)
              is NewOrder.Market -> Order.Market(type.sizing)
              is NewOrder.TriggerLimit ->
                  Order.TriggerLimit(type.size, type.price, type.trigger.asAccepted(isSpot))
              is NewOrder.TriggerMarket ->
                  Order.TriggerMarket(type.sizing, type.trigger.asAccepted(isSpot))
            },
    )
  }

  suspend fun get(credential: Credential.ApiKey, order: OrderIdentifier): Order =
      find(credential, order) ?: throw ExecutionHostException(orderNotFound(order.words()))

  /** Each order asked for with its own read, since Bybit reads one at a time. */
  suspend fun getSeveral(credential: Credential.ApiKey, orders: OrderIdentifiers): List<Order> =
      orders.each().mapNotNull { (_, order) -> find(credential, order) }

  /**
   * The open orders. An order Bybit lists among its working orders that reads as closed is left
   * out, so that the listing holds open orders whatever Bybit lists: a page can be empty and have a
   * cursor.
   */
  suspend fun listOpen(
      credential: Credential.ApiKey,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> =
      when (scope) {
        OrdersScope.Global -> {
          // Every open order is one page, so no cursor was ever given out.
          if (cursor != null) throw notACursor()
          Page(openOrders(credential).filterNot { it.state.isClosed() })
        }
        is OrdersScope.ByInstrument -> {
          val instrument = scope.instrument
          val listing = "open orders of ${instrument.name()}"
          val result =
              client.getOrdersPage(
                  credentials = credential,
                  category = instrument.category(),
                  symbol = instrument.toBybitSymbol(),
                  cursor = cursor?.nativeCursor(listing),
                  limit = OPEN_ORDER_PAGE_SIZE)
          Page(
              items =
                  result.list
                      .map { it.toOrder(instrument) }
                      .filterNot { it.state.isClosed() }
                      .sortedByDescending { it.createdAt },
              nextCursor = result.nextPageCursor.issuedBy(listing))
        }
      }

  /**
   * Bybit returns at most 7 days of order history per request, newest created first. Walks windows
   * back from the upper bound with a created-time cursor, so pages across categories merge in
   * reverse chronological order and orders sharing a millisecond survive page boundaries. A bound
   * is on when an order was created, which is the time Bybit's history is asked by.
   *
   * An order that closed with nothing traded is listed for 24 hours, if it was created in the last
   * 7 days: Bybit lists no other.
   */
  suspend fun listClosed(
      credential: Credential.ApiKey,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> {
    val instrument = (query.scope as? OrdersScope.ByInstrument)?.instrument
    val categories = instrument?.let { listOf(it.category()) } ?: EVERY_CATEGORY
    val start =
        cursor?.decodeCursor<HistoryCursor>()
            ?: run {
              val now = clock.now()
              val before = (query.bound as? TimeBound.Before)?.before
              val after = (query.bound as? TimeBound.After)?.after
              val upper = minOf(before ?: now, now).toEpochMilliseconds()
              val retained = (now - HISTORY_RETENTION).toEpochMilliseconds()
              val lower = maxOf(after?.toEpochMilliseconds() ?: retained, retained)
              if (lower > upper) return Page(emptyList())
              HistoryCursor(lower = lower, upper = upper)
            }
    return walkWindows(start, { it.encodeCursor() }) { position ->
      closedOrderWindow(credential, instrument, categories, position)
    }
  }

  private suspend fun closedOrderWindow(
      credential: Credential.ApiKey,
      instrument: Instrument?,
      categories: List<BybitProductType>,
      position: HistoryCursor,
  ): Pair<List<Order>, HistoryCursor?> = coroutineScope {
    val windowStart = maxOf(position.lower, position.upper + 1 - HISTORY_WINDOW.inWholeMilliseconds)
    val oldestUntraded = (clock.now() - UNTRADED_REACH).toEpochMilliseconds()
    // What closed with nothing traded is a listing of its own, and merges as a category does.
    val listings =
        categories.map { ClosedOrderListing(it, emptyList(), windowStart) } +
            if (position.upper < oldestUntraded) emptyList()
            else
                categories.map {
                  ClosedOrderListing(it, UNTRADED_STATUSES, maxOf(windowStart, oldestUntraded))
                }
    val pages =
        listings
            .map { listing ->
              async {
                val history =
                    client
                        .getOrdersHistory(
                            credentials = credential,
                            category = listing.category,
                            symbol = instrument?.toBybitSymbol(),
                            orderStatuses = listing.statuses,
                            startTime = listing.from,
                            endTime = position.upper + 1,
                            limit = CLOSED_ORDER_PAGE_SIZE)
                        .list
                val oldest = history.minOfOrNull { it.createdAtMillis() }
                val orders =
                    if (instrument != null) history.map { it.toOrder(instrument) }
                    else history.toHistoryOrders(listing.category)
                ClosedOrderPage(orders, oldest.takeIf { history.size >= CLOSED_ORDER_PAGE_SIZE })
              }
            }
            .awaitAll()
    val watermark = pages.mapNotNull { it.cutAt }.maxOrNull() ?: windowStart
    val reached =
        pages
            .flatMap { it.orders }
            .filter { it.createdAt.toEpochMilliseconds() in watermark..position.upper }
            .filterNot {
              it.createdAt.toEpochMilliseconds() == position.upper && it.id in position.seen
            }
            .distinctBy { it.id }
            .sortedWith(compareByDescending<Order> { it.createdAt }.thenByDescending { it.id })
    // What the history holds that is still working is not a closed order.
    val orders = reached.filter { it.state.isClosed() }
    val windowExhausted = pages.none { it.cutAt != null }
    if (windowExhausted && windowStart <= position.lower) return@coroutineScope orders to null
    if (!windowExhausted && watermark == position.upper && reached.isEmpty()) {
      throw bybitError(
          ErrorCodes.UPSTREAM_FAILURE,
          "Bybit returned more than $CLOSED_ORDER_PAGE_SIZE closed orders at ${position.upper}ms")
    }
    val seenAtWatermark =
        reached.filter { it.createdAt.toEpochMilliseconds() == watermark }.map { it.id }
    val seen = if (watermark == position.upper) position.seen + seenAtWatermark else seenAtWatermark
    orders to position.copy(upper = watermark, seen = seen)
  }

  suspend fun listFills(
      credential: Credential.ApiKey,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> =
      when (query) {
        is FillsQuery.ByOrderId -> {
          // An order ID lookup ignores time, so it needs no walk, and pages by Bybit's own cursor.
          val id =
              parseOrderId(query.orderId)
                  ?: throw ExecutionHostException(orderNotFound("order ${query.orderId}"))
          val listing = "fills of order $id"
          val result =
              client.getExecutions(
                  credentials = credential,
                  category = id.instrument.category(),
                  orderId = id.nativeId,
                  execType = "Trade",
                  limit = FILL_PAGE_SIZE,
                  cursor = cursor?.nativeCursor(listing))
          Page(
              items = result.list.map { it.toFill(id.instrument) },
              nextCursor = result.nextPageCursor.issuedBy(listing))
        }
        is FillsQuery.ByInstrument -> {
          val instrument = query.instrument
          listFillsWindowed(
              credential, listOf(instrument.category()), instrument.toBybitSymbol(), cursor) {
                  _,
                  executions ->
                executions.map { it.toFill(instrument) }
              }
        }
        FillsQuery.Global ->
            listFillsWindowed(credential, EVERY_CATEGORY, symbol = null, cursor) {
                category,
                executions ->
              val instruments = client.instrumentsDescribed(category, executions.map { it.symbol })
              executions.mapNotNull { execution ->
                instruments[execution.symbol]?.let { execution.toFill(it) }
              }
            }
      }

  /**
   * Bybit answers an unbounded request with the last 7 days and serves at most 7 days at a time,
   * newest first, so this walks windows back through the retained history with a time cursor, as
   * the closed orders do: a page ends at the newest instant a category was cut at, so the
   * categories merge in reverse chronological order across pages, and fills sharing that instant
   * survive the boundary.
   */
  private suspend fun listFillsWindowed(
      credential: Credential.ApiKey,
      categories: List<BybitProductType>,
      symbol: String?,
      cursor: String?,
      toFills: suspend (BybitProductType, List<BybitV5Execution>) -> List<Fill>,
  ): Page<Fill> {
    val start =
        cursor?.decodeCursor<HistoryCursor>()
            ?: clock.now().let { now ->
              HistoryCursor(
                  lower = (now - HISTORY_RETENTION).toEpochMilliseconds(),
                  upper = now.toEpochMilliseconds())
            }
    return walkWindows(start, { it.encodeCursor() }) { position ->
      fillWindow(credential, categories, symbol, position, toFills)
    }
  }

  private suspend fun fillWindow(
      credential: Credential.ApiKey,
      categories: List<BybitProductType>,
      symbol: String?,
      position: HistoryCursor,
      toFills: suspend (BybitProductType, List<BybitV5Execution>) -> List<Fill>,
  ): Pair<List<Fill>, HistoryCursor?> {
    val windowStart = maxOf(position.lower, position.upper - HISTORY_WINDOW.inWholeMilliseconds)
    val runs =
        categories.map { category ->
          category to executionsBack(credential, category, symbol, windowStart, position.upper)
        }
    val cut = runs.filter { (_, run) -> run.cut }
    val watermark =
        cut.maxOfOrNull { (_, run) -> run.executions.minOf { it.executedAtMillis() } }
            ?: windowStart
    val fills =
        runs
            .flatMap { (category, run) ->
              val reached =
                  run.executions
                      .filter { it.executedAtMillis() >= watermark }
                      .filterNot {
                        it.executedAtMillis() == position.upper && it.execId in position.seen
                      }
                      .distinctBy { it.execId }
              if (reached.isEmpty()) emptyList() else toFills(category, reached)
            }
            // Bybit can answer one derivatives category with what is in the other, as it does for
            // orders, and a fill both answer with is one fill.
            .distinctBy { it.id }
            .sortedByDescending { it.executedAt }
    if (cut.isEmpty()) {
      val next =
          if (windowStart > position.lower) {
            position.copy(upper = windowStart - 1, seen = emptyList())
          } else {
            null
          }
      return fills to next
    }
    val seenAtWatermark =
        runs.flatMap { (_, run) ->
          run.executions.filter { it.executedAtMillis() == watermark }.map { it.execId }
        }
    val seen = if (watermark == position.upper) position.seen + seenAtWatermark else seenAtWatermark
    return fills to position.copy(upper = watermark, seen = seen.distinct())
  }

  /**
   * A category's executions from [upper] back, by Bybit's own cursor until they span more than one
   * instant or end, since a time cursor cannot step into an instant holding more than a page: a
   * market order sweeping a book fills many times at once.
   */
  private suspend fun executionsBack(
      credential: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      windowStart: Long,
      upper: Long,
  ): ExecutionRun {
    val executions = mutableListOf<BybitV5Execution>()
    var native: String? = null
    repeat(MAX_PAGES_PER_INSTANT) {
      val page = waitingOutRateLimit {
        client.getExecutions(
            credentials = credential,
            category = category,
            symbol = symbol,
            startTime = windowStart,
            endTime = upper,
            execType = "Trade",
            limit = FILL_PAGE_SIZE,
            cursor = native)
      }
      executions += page.list
      native = page.nextPageCursor?.takeIf { it.isNotBlank() }
      if (page.list.isEmpty() || native == null) return ExecutionRun(executions, cut = false)
      if (executions.minOf { it.executedAtMillis() } < executions.maxOf { it.executedAtMillis() }) {
        return ExecutionRun(executions, cut = true)
      }
    }
    throw bybitError(
        ErrorCodes.UPSTREAM_FAILURE,
        "Bybit returned more than ${MAX_PAGES_PER_INSTANT * FILL_PAGE_SIZE} $category fills at ${upper}ms")
  }

  /**
   * Cancels one order. Bybit answers a cancel of an order it has closed as it answers one of an
   * order it never held, so an order that is not found is looked up, to say which of the two it is
   * ([notFound]).
   */
  suspend fun cancel(credential: Credential.ApiKey, order: OrderIdentifier) {
    when (order) {
      is OrderIdentifier.ById -> {
        val id =
            parseOrderId(order.orderId)
                ?: throw ExecutionHostException(orderNotFound(order.words()))
        cancelIn(credential, id.instrument, order, orderId = id.nativeId)
      }
      is OrderIdentifier.ByClientOrderIdForInstrument ->
          cancelIn(credential, order.instrument, order, orderLinkId = order.clientOrderId)
      is OrderIdentifier.ByClientOrderId ->
          when (val result = cancelByClientIds(credential, listOf(order.clientOrderId)).single()) {
            is CancelResult.Accepted -> Unit
            is CancelResult.Failed -> throw ExecutionHostException(result.error)
          }
    }
  }

  private suspend fun cancelIn(
      credential: Credential.ApiKey,
      instrument: Instrument,
      order: OrderIdentifier,
      orderId: String? = null,
      orderLinkId: String? = null,
  ) {
    val cancel =
        BybitV5CancelOrder(
            category = instrument.category(),
            symbol = instrument.toBybitSymbol(),
            orderId = orderId,
            orderLinkId = orderLinkId)
    try {
      client.cancelOrder(credential, cancel)
    } catch (e: ExecutionHostException) {
      val error = notFound(credential, order, e.error) ?: return
      throw if (error === e.error) e else ExecutionHostException(error, e)
    }
  }

  /** A result for each identifier as it was given, in the order they were given. */
  suspend fun cancelSeveral(
      credential: Credential.ApiKey,
      orders: OrderIdentifiers,
  ): List<CancelResult> =
      when (orders) {
        is OrderIdentifiers.ByIds -> cancelByIds(credential, orders.orderIds)
        is OrderIdentifiers.ByClientOrderIds -> cancelByClientIds(credential, orders.clientOrderIds)
        is OrderIdentifiers.ByClientOrderIdsForInstrument ->
            cancelByClientIdsIn(credential, orders.instrument, orders.clientOrderIds)
      }

  private suspend fun cancelByIds(
      credential: Credential.ApiKey,
      orderIds: List<String>,
  ): List<CancelResult> {
    val parsed = orderIds.distinct().map { it to parseOrderId(it) }
    val unreadable =
        parsed
            .filter { (_, id) -> id == null }
            .map { (given, _) -> CancelResult.Failed(given, orderNotFound("order $given")) }
    val cancelled = coroutineScope {
      parsed
          .mapNotNull { (given, id) -> id?.let { given to it } }
          .groupBy { (_, id) -> id.instrument.category() }
          .flatMap { (category, ids) ->
            ids.chunked(BATCH_CANCEL_SIZE).map { chunk ->
              async {
                cancelBatch(
                    credential,
                    category,
                    chunk.map { (given, id) ->
                      Cancel(
                          identifier = given,
                          order = OrderIdentifier.ById(given),
                          item =
                              BybitV5BatchCancelOrderItem(
                                  symbol = id.instrument.toBybitSymbol(), orderId = id.nativeId))
                    })
              }
            }
          }
          .awaitAll()
          .flatten()
    }
    return orderIds.inOrderGiven(unreadable + cancelled)
  }

  private suspend fun cancelByClientIdsIn(
      credential: Credential.ApiKey,
      instrument: Instrument,
      clientIds: List<String>,
  ): List<CancelResult> {
    val category = instrument.category()
    val symbol = instrument.toBybitSymbol()
    val cancelled = coroutineScope {
      clientIds
          .distinct()
          .chunked(BATCH_CANCEL_SIZE)
          .map { chunk ->
            async {
              cancelBatch(
                  credential,
                  category,
                  chunk.map {
                    Cancel(
                        identifier = it,
                        order = OrderIdentifier.ByClientOrderIdForInstrument(instrument, it),
                        item = BybitV5BatchCancelOrderItem(symbol = symbol, orderLinkId = it))
                  })
            }
          }
          .awaitAll()
          .flatten()
    }
    return clientIds.inOrderGiven(cancelled)
  }

  /**
   * Bybit cancels by the caller's ID only within a market, so each order's market is found first:
   * among the open orders, read again after a moment when one is missing, since a new order takes
   * that long to show, and then by a read of its own.
   */
  private suspend fun cancelByClientIds(
      credential: Credential.ApiKey,
      clientIds: List<String>,
  ): List<CancelResult> {
    if (clientIds.isEmpty()) return emptyList()
    var open = openOrders(credential)
    if (clientIds.any { id -> open.none { it.clientOrderId == id } }) {
      delay(OPEN_ORDER_SETTLE)
      open = openOrders(credential)
    }
    val openByClientId = open.filter { it.clientOrderId != null }.associateBy { it.clientOrderId }

    val failed = mutableListOf<CancelResult>()
    val byInstrument = linkedMapOf<Instrument, MutableList<String>>()
    for (clientId in clientIds.distinct()) {
      val held =
          openByClientId[clientId]
              ?: try {
                findByClientId(credential, clientId)
              } catch (e: ExecutionHostException) {
                failed += CancelResult.Failed(clientId, e.error)
                continue
              }
      when {
        held == null ->
            failed +=
                CancelResult.Failed(clientId, orderNotFound("order with client order ID $clientId"))
        held.state.isClosed() -> failed += CancelResult.Failed(clientId, closed(held))
        else -> byInstrument.getOrPut(held.instrument) { mutableListOf() }.add(clientId)
      }
    }
    val cancelled = coroutineScope {
      byInstrument
          .map { (instrument, ids) -> async { cancelByClientIdsIn(credential, instrument, ids) } }
          .awaitAll()
          .flatten()
    }
    return clientIds.inOrderGiven(failed + cancelled)
  }

  /** One of Bybit's batch cancels, which takes one category and answers each item in its place. */
  private suspend fun cancelBatch(
      credential: Credential.ApiKey,
      category: BybitProductType,
      cancels: List<Cancel>,
  ): List<CancelResult> {
    val answers =
        try {
          client
              .cancelBatchOrders(
                  credential, BybitV5BatchCancelOrderRequest(category, cancels.map { it.item }))
              .extInfo
        } catch (e: ExecutionHostException) {
          return cancels.map { CancelResult.Failed(it.identifier, e.error) }
        }
    return cancels.mapIndexed { i, cancel ->
      val error =
          answers.getOrNull(i).cancelError()?.let { refused ->
            try {
              notFound(credential, cancel.order, refused)
            } catch (e: ExecutionHostException) {
              e.error
            }
          }
      if (error == null) CancelResult.Accepted(cancel.identifier)
      else CancelResult.Failed(cancel.identifier, error)
    }
  }

  /**
   * What a cancel that failed with [error] comes to, null when the order was cancelled after all.
   * Any other failure than the order not being found is itself. An order Bybit did not find is
   * looked up:
   * - one the account does not hold is not found;
   * - one it holds closed is the failure of cancelling a closed order;
   * - a spot order that waits on a trigger is not among the orders Bybit cancels unless it is asked
   *   among those, so it is cancelled again as a stop order, and as a take profit or stop loss
   *   order.
   *
   * The lookup is what tells the three apart, so when it fails this throws what it failed with: the
   * caller is never told that an order does not exist when the host could not find out.
   */
  private suspend fun notFound(
      credential: Credential.ApiKey,
      order: OrderIdentifier,
      error: ExecutionError,
  ): ExecutionError? {
    if (error.code != ErrorCodes.ORDER_NOT_FOUND) return error
    val held = find(credential, order) ?: return error
    if (held.state.isClosed())
        return closed(held)
            .copy(nativeCode = error.nativeCode, nativeDescription = error.nativeDescription)
    val id = parseOrderId(held.id)
    val waitsOnTrigger = held.type is Order.TriggerLimit || held.type is Order.TriggerMarket
    if (id == null || !waitsOnTrigger || id.instrument.category() != BybitProductType.spot)
        return error
    var last = error
    for (filter in listOf(BybitV5OrderFilter.StopOrder, BybitV5OrderFilter.tpslOrder)) {
      try {
        client.cancelOrder(
            credential,
            BybitV5CancelOrder(
                category = BybitProductType.spot,
                symbol = id.instrument.toBybitSymbol(),
                orderId = id.nativeId,
                orderFilter = filter))
        return null
      } catch (e: ExecutionHostException) {
        if (e.error.code != ErrorCodes.ORDER_NOT_FOUND) return e.error
        last = e.error
      }
    }
    return last
  }

  suspend fun cancelAll(credential: Credential.ApiKey, scope: OrdersScope) {
    when (scope) {
      OrdersScope.Global -> cancelAllGlobal(credential)
      is OrdersScope.ByInstrument -> {
        val instrument = scope.instrument
        val category = instrument.category()
        val symbol = instrument.toBybitSymbol()
        val filters =
            if (category == BybitProductType.spot)
                listOf(null, BybitV5OrderFilter.StopOrder, BybitV5OrderFilter.tpslOrder)
            else listOf(null)
        cancelEach(
            filters.map { filter ->
              suspend {
                client.cancelAllOrders(
                    credential,
                    BybitV5CancelAllOrders(
                        category = category, symbol = symbol, orderFilter = filter))
              }
            })
      }
    }
  }

  /**
   * Bybit cancels all by category, and a category of derivatives by settlement coin. Inverse
   * markets each settle in their own base coin, so those are cancelled market by market, in each
   * market that has an open order.
   */
  private suspend fun cancelAllGlobal(credential: Credential.ApiKey) {
    val requests =
        listOf(
            BybitV5CancelAllOrders(category = BybitProductType.spot),
            BybitV5CancelAllOrders(
                category = BybitProductType.spot, orderFilter = BybitV5OrderFilter.StopOrder),
            BybitV5CancelAllOrders(
                category = BybitProductType.spot, orderFilter = BybitV5OrderFilter.tpslOrder),
            BybitV5CancelAllOrders(category = BybitProductType.linear, settleCoin = "USDT"),
            BybitV5CancelAllOrders(category = BybitProductType.linear, settleCoin = "USDC"))
    val cancels =
        requests.map { request -> suspend { client.cancelAllOrders(credential, request) } } +
            suspend {
              cancelEach(
                  openOrderPages(credential, BybitProductType.inverse)
                      .map { it.symbol }
                      .distinct()
                      .map { symbol ->
                        suspend {
                          client.cancelAllOrders(
                              credential,
                              BybitV5CancelAllOrders(
                                  category = BybitProductType.inverse, symbol = symbol))
                        }
                      })
            }
    cancelEach(cancels)
  }

  private suspend fun find(credential: Credential.ApiKey, order: OrderIdentifier): Order? =
      when (order) {
        is OrderIdentifier.ById -> parseOrderId(order.orderId)?.let { findById(credential, it) }
        is OrderIdentifier.ByClientOrderId -> findByClientId(credential, order.clientOrderId)
        is OrderIdentifier.ByClientOrderIdForInstrument ->
            findByClientIdIn(credential, order.instrument, order.clientOrderId)
      }

  /** Among the working orders first, and then in the history, where a closed order is. */
  private suspend fun findById(credential: Credential.ApiKey, id: BybitOrderId): Order? {
    val category = id.instrument.category()
    val symbol = id.instrument.toBybitSymbol()
    val order =
        client
            .getOrders(
                credentials = credential,
                category = category,
                symbol = symbol,
                orderId = id.nativeId)
            .firstOrNull()
            ?: client
                .getOrdersHistory(
                    credentials = credential,
                    category = category,
                    symbol = symbol,
                    orderId = id.nativeId,
                    limit = 1)
                .list
                .firstOrNull()
            ?: return null
    return order.toOrder(id.instrument)
  }

  private suspend fun findByClientId(credential: Credential.ApiKey, clientId: String): Order? {
    for (category in CLIENT_ID_LOOKUP_CATEGORIES) {
      val order =
          client
              .getOrders(credentials = credential, category = category, orderLinkId = clientId)
              .firstOrNull()
              ?: client
                  .getOrdersHistory(
                      credentials = credential,
                      category = category,
                      orderLinkId = clientId,
                      limit = 1)
                  .list
                  .firstOrNull()
      if (order != null) {
        return order.toOrder(
            client.instrumentsCovering(category, listOf(order.symbol)).getValue(order.symbol))
      }
    }
    return null
  }

  private suspend fun findByClientIdIn(
      credential: Credential.ApiKey,
      instrument: Instrument,
      clientId: String,
  ): Order? {
    val category = instrument.category()
    val symbol = instrument.toBybitSymbol()
    val order =
        client
            .getOrders(
                credentials = credential,
                category = category,
                symbol = symbol,
                orderLinkId = clientId)
            .firstOrNull { it.symbol == symbol }
            ?: client
                .getOrdersHistory(
                    credentials = credential,
                    category = category,
                    symbol = symbol,
                    orderLinkId = clientId,
                    limit = 1)
                .list
                .firstOrNull { it.symbol == symbol }
    return order?.toOrder(instrument)
  }

  /** Every open order of the account, newest first: Bybit lists them by category. */
  private suspend fun openOrders(credential: Credential.ApiKey): List<Order> = coroutineScope {
    val spot = async { openOrderPages(credential, BybitProductType.spot) }
    val inverse = async { openOrderPages(credential, BybitProductType.inverse) }
    val linearUsdt = async { openOrderPages(credential, BybitProductType.linear, "USDT") }
    val linearUsdc = async { openOrderPages(credential, BybitProductType.linear, "USDC") }
    (spot.await().toOrders(BybitProductType.spot) +
            inverse.await().toOrders(BybitProductType.inverse) +
            (linearUsdt.await() + linearUsdc.await()).toOrders(BybitProductType.linear))
        .sortedByDescending { it.createdAt }
  }

  private suspend fun openOrderPages(
      credential: Credential.ApiKey,
      category: BybitProductType,
      settleCoin: String? = null,
  ): List<BybitV5Order> {
    val orders = mutableListOf<BybitV5Order>()
    var cursor: String? = null
    do {
      val page =
          client.getOrdersPage(
              credentials = credential,
              category = category,
              settleCoin = settleCoin,
              cursor = cursor,
              limit = OPEN_ORDER_PAGE_SIZE)
      orders.addAll(page.list)
      cursor = page.nextPageCursor
    } while (!cursor.isNullOrEmpty())
    return orders
  }

  private suspend fun List<BybitV5Order>.toOrders(category: BybitProductType): List<Order> {
    val instruments = client.instrumentsCovering(category, map { it.symbol })
    return map { it.toOrder(instruments.getValue(it.symbol)) }
  }

  private suspend fun List<BybitV5Order>.toHistoryOrders(category: BybitProductType): List<Order> {
    val instruments = client.instrumentsDescribed(category, map { it.symbol })
    return mapNotNull { order -> instruments[order.symbol]?.let { order.toOrder(it) } }
  }
}

private fun closed(order: Order): ExecutionError =
    orderAlreadyClosed("order ${order.id}", order.state)

/** One order of a batch cancel: as it was named, as it is read, and as Bybit is asked. */
private class Cancel(
    val identifier: String,
    val order: OrderIdentifier,
    val item: BybitV5BatchCancelOrderItem,
)

/** One request of a window: a [category]'s orders created since [from], in [statuses] if any. */
private class ClosedOrderListing(
    val category: BybitProductType,
    val statuses: List<BybitV5OrderStatus>,
    val from: Long,
)

/** A listing's closed [orders], [cutAt] the oldest created time when Bybit holds older ones. */
private class ClosedOrderPage(val orders: List<Order>, val cutAt: Long?)

/** [executions] from the newest back, [cut] when Bybit holds older ones in the window. */
private class ExecutionRun(val executions: List<BybitV5Execution>, val cut: Boolean)

/**
 * Where a walk back through history stands: [upper] is the newest instant left to read, down to
 * [lower], and [seen] the items at [upper] already returned.
 */
@Serializable
private data class HistoryCursor(
    val lower: Long,
    val upper: Long,
    val seen: List<String> = emptyList(),
)

/** Bybit's answer to one cancel of a batch as an error, or null when it accepted the cancel. */
private fun BybitV5BatchRetExtInfoItem?.cancelError(): ExecutionError? =
    if (this == null) ExecutionError(ErrorCodes.UPSTREAM_FAILURE, "Bybit gave no result")
    else bybitRetCodeError(code, msg)?.error

/**
 * Bybit has post only as a time in force, so it cannot be told an order is post only and also to
 * fill at once or be cancelled. Such an order is refused: it is never sent as one or the other.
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
              message = "On Bybit, a post only order must be good till cancelled",
              issues =
                  listOf(
                      ExecutionError.Issue(
                          "$at.post_only", "A post only order cannot be $timeInForce on Bybit")),
          ))
}

/**
 * The position an order is for. With no effect stated it is the one-way position; with one, it is
 * the side of a hedged position the order opens or closes.
 */
private fun positionIdx(side: OrderSide, effect: PositionEffect?): Int =
    when (effect) {
      null -> 0
      PositionEffect.OPEN -> if (side == OrderSide.BUY) 1 else 2
      PositionEffect.CLOSE -> if (side == OrderSide.BUY) 2 else 1
    }

private fun BybitV5NewOrder.limit(
    size: BigDecimal,
    price: BigDecimal,
    timeInForce: LimitOrderTif,
    postOnly: Boolean,
): BybitV5NewOrder =
    copy(
        orderType = BybitV5OrderType.Limit,
        qty = size,
        price = price,
        timeInForce =
            if (postOnly) BybitV5TimeInForce.PostOnly
            else
                when (timeInForce) {
                  LimitOrderTif.GTC -> BybitV5TimeInForce.GTC
                  LimitOrderTif.FOK -> BybitV5TimeInForce.FOK
                  LimitOrderTif.IOC -> BybitV5TimeInForce.IOC
                })

/**
 * Spot sizes a market order in the base coin or the quote coin; a contract is sized in contracts.
 */
private fun BybitV5NewOrder.market(sizing: MarketSizing, timeInForce: MarketOrderTif) =
    copy(
        orderType = BybitV5OrderType.Market,
        qty =
            when (sizing) {
              is MarketSizing.Size -> sizing.size
              is MarketSizing.Notional -> sizing.notional
            },
        marketUnit =
            if (category == BybitProductType.spot) {
              when (sizing) {
                is MarketSizing.Size -> BybitV5MarketUnit.baseCoin
                is MarketSizing.Notional -> BybitV5MarketUnit.quoteCoin
              }
            } else null,
        timeInForce =
            when (timeInForce) {
              MarketOrderTif.IOC -> BybitV5TimeInForce.IOC
              MarketOrderTif.FOK -> BybitV5TimeInForce.FOK
            })

/**
 * The trigger as Bybit accepted it. A spot order was placed with no direction, as Bybit takes none,
 * so its trigger has no condition: Bybit was not told one, and reports none when the order is read.
 */
private fun Trigger.asAccepted(isSpot: Boolean): Trigger =
    if (isSpot) copy(condition = null) else this

/**
 * A contract's trigger states its direction and the price it watches. Spot has neither field: its
 * trigger is a stop order, which watches the last trade and fires on reaching the price.
 */
private fun BybitV5NewOrder.triggered(trigger: Trigger): BybitV5NewOrder =
    if (category == BybitProductType.spot) {
      copy(triggerPrice = trigger.price, orderFilter = BybitV5OrderFilter.StopOrder)
    } else {
      copy(
          triggerPrice = trigger.price,
          triggerDirection =
              when (trigger.condition) {
                TriggerCondition.REF_PRICE_GTE -> 1
                TriggerCondition.REF_PRICE_LTE -> 2
                // The market's rules have refused an order that states none before this.
                null ->
                    throw bybitError(
                        ErrorCodes.VALIDATION_FAILED,
                        "A trigger on an order you submit must state its condition")
              },
          triggerBy =
              when (trigger.reference) {
                TriggerReferencePrice.LAST_TRADE -> BybitV5TriggerBy.LastPrice
                TriggerReferencePrice.INDEX -> BybitV5TriggerBy.IndexPrice
                TriggerReferencePrice.MARK -> BybitV5TriggerBy.MarkPrice
                TriggerReferencePrice.BEST_BID,
                TriggerReferencePrice.BEST_ASK,
                null -> null
              })
    }

/**
 * A cursor of Bybit's own as the cursor a listing gives out: it says which [listing] it is of, so
 * that it is taken back only by the listing that gave it.
 */
@Serializable private data class NativeCursor(val listing: String, val native: String)

/** Bybit's cursor as the cursor of [listing], null when Bybit gave none. */
private fun String?.issuedBy(listing: String): String? =
    this?.takeIf { it.isNotBlank() }?.let { NativeCursor(listing, it).encodeCursor() }

/**
 * Bybit's cursor out of a cursor [listing] gave. Anything else is refused with
 * [ErrorCodes.INVALID_REQUEST], so that Bybit is sent no cursor but its own.
 */
private fun String.nativeCursor(listing: String): String =
    decodeCursor<NativeCursor>().takeIf { it.listing == listing }?.native ?: throw notACursor()
