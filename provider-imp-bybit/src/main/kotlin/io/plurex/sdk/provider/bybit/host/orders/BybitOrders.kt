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

/**
 * Statuses of orders that closed with nothing traded. Bybit lists these only when asked by status.
 */
private val UNTRADED_STATUSES =
    listOf(
        BybitV5OrderStatus.Cancelled, BybitV5OrderStatus.Rejected, BybitV5OrderStatus.Deactivated)

/**
 * How far back orders are asked for by status. Bybit refuses more than 7 days, so this is just
 * under.
 */
private val UNTRADED_REACH = 7.days - 1.minutes
private const val MAX_PAGES_PER_INSTANT = 20

/**
 * How long to wait for a new order to appear among the open orders before looking it up directly.
 */
private val OPEN_ORDER_SETTLE = 300.milliseconds

private val EVERY_CATEGORY =
    listOf(BybitProductType.spot, BybitProductType.linear, BybitProductType.inverse)

/**
 * The categories to query in a lookup by orderLinkId. For either derivatives category, Bybit
 * ignores the category, settleCoin and symbol and returns orders of both. One derivatives query
 * therefore covers linear and inverse.
 */
private val CLIENT_ID_LOOKUP_CATEGORIES = listOf(BybitProductType.linear, BybitProductType.spot)

/**
 * An account's orders and fills on Bybit. An order ID consists of the market's name and Bybit's own
 * ID ([toOrderId]). An ID in any other form matches no order.
 */
class BybitOrders(
    private val client: BybitV5ClientApi,
    private val markets: MarketCatalogue,
    private val clock: Clock = Clock.System,
) {

  /**
   * Checks [order] against the rules of its market and then places it unchanged. The returned order
   * is pending, with nothing traded. Bybit's answer holds only an ID, so the rest is what was asked
   * for, without the options that Bybit has not yet reported. Bybit gives no time in this answer,
   * so the order has no time of last change.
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
            // Spot markets do not offer reduce only or a position effect.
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

  /** Reads each order in a separate request, because Bybit reads one at a time. */
  suspend fun getSeveral(credential: Credential.ApiKey, orders: OrderIdentifiers): List<Order> =
      orders.each().mapNotNull { (_, order) -> find(credential, order) }

  /**
   * The open orders. Bybit can list an order that has already closed among its working orders. Such
   * an order is left out, so a page can be empty and still have a cursor.
   */
  suspend fun listOpen(
      credential: Credential.ApiKey,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> =
      when (scope) {
        OrdersScope.Global -> {
          // All open orders are returned on one page, so this listing never issues a cursor.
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
   * Bybit returns at most 7 days of order history in one request, newest first by creation time.
   * This function reads window by window, backwards from the upper bound, with a cursor based on
   * creation time. That keeps the categories in newest-first order across pages. It also returns
   * every order if several share a millisecond at the end of a page. A time bound applies to when
   * an order was created, because Bybit queries its history by that time.
   *
   * An order that closed with nothing traded is listed for only 24 hours, and only if it was
   * created in the last 7 days. Bybit does not list others.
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
    // Orders that closed with nothing traded need a separate listing. It is merged like another
    // category.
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
    // The history can hold orders that are still working. Those are not closed orders.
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
          // A lookup by order ID ignores time, so it reads no windows. It uses Bybit's own cursor.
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
   * Bybit returns the last 7 days if a request has no time range, and at most 7 days in one
   * request, newest first. This function reads the retained history window by window with a time
   * cursor, as the closed orders do. If a category has more fills than were read, the page ends at
   * the oldest fill read for it. The latest such time is used for all categories. That keeps the
   * categories in newest-first order across pages, and every fill at that instant is still
   * returned.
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
            // Bybit can return a fill of one derivatives category in the answer for the other, as
            // it does for orders. A fill that is in both answers is counted once.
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
   * Reads a category's executions backwards from [upper]. It follows Bybit's own cursor until the
   * executions span more than one instant, or until there are no more. A time cursor cannot split
   * an instant that holds more than a page of fills, which happens when a market order fills
   * against many orders at once.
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
   * Cancels one order. Bybit gives the same answer for an order that is already closed and for one
   * that never existed. An order that is not found is therefore looked up, to report which of the
   * two it is ([notFound]).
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

  /** One result for each identifier, in the order given and named as the caller named it. */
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
   * Bybit cancels by client order ID only within a market, so the market of each order is found
   * first. The open orders are read first. If an order is missing they are read again after a
   * moment, because a new order takes that long to appear. An order that is still missing is looked
   * up directly.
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

  /**
   * One batch cancel request to Bybit. It covers one category, and its answers are in the order of
   * the items.
   */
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
   * Works out the error to report for a cancel that failed with [error]. Returns null if the order
   * was cancelled after all. An error other than order not found is returned unchanged. Otherwise
   * the order is looked up:
   * - If the account has no such order, the error is order not found.
   * - If the order is closed, the error is that of cancelling a closed order.
   * - If it is a spot order that waits on a trigger, it is cancelled again as a stop order, and
   *   then as a take profit or stop loss order. Bybit cancels such an order only when asked for
   *   that kind.
   *
   * If the lookup fails, its error is thrown. The caller is then never told that an order does not
   * exist when the host could not check.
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
   * Bybit cancels all orders by category, and for derivatives also by settlement coin. Each inverse
   * market settles in its own base coin. Inverse orders are therefore cancelled market by market,
   * in every market that has an open order.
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

  /** Looks among the working orders first, and then in the history, which holds closed orders. */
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

  /** Every open order of the account, newest first. Bybit lists them by category. */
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

/**
 * One order of a batch cancel: the caller's name for it, its parsed identifier and Bybit's request
 * item.
 */
private class Cancel(
    val identifier: String,
    val order: OrderIdentifier,
    val item: BybitV5BatchCancelOrderItem,
)

/**
 * One request within a window: orders of [category] created since [from], filtered by [statuses] if
 * any.
 */
private class ClosedOrderListing(
    val category: BybitProductType,
    val statuses: List<BybitV5OrderStatus>,
    val from: Long,
)

/**
 * The [orders] of one request. [cutAt] is the oldest creation time read, if Bybit may hold older
 * orders.
 */
private class ClosedOrderPage(val orders: List<Order>, val cutAt: Long?)

/**
 * The newest [executions] of a window. [cut] is true if Bybit holds older ones in the same window.
 */
private class ExecutionRun(val executions: List<BybitV5Execution>, val cut: Boolean)

/**
 * The position in a history listing. The history is read backwards from [upper], the newest time
 * not yet finished, to [lower]. [seen] holds the items at [upper] that were already returned.
 */
@Serializable
private data class HistoryCursor(
    val lower: Long,
    val upper: Long,
    val seen: List<String> = emptyList(),
)

/** The error of one item in a batch cancel, or null if Bybit accepted the cancel. */
private fun BybitV5BatchRetExtInfoItem?.cancelError(): ExecutionError? =
    if (this == null) ExecutionError(ErrorCodes.UPSTREAM_FAILURE, "Bybit gave no result")
    else bybitRetCodeError(code, msg)?.error

/**
 * Refuses an order that is post only and must also fill immediately or be cancelled. Bybit has post
 * only as a time in force, so it cannot take both. The order is never sent with only one of the
 * two.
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
 * Bybit's number for the position that an order is for. With no effect, that is the one-way
 * position. With an effect, it is the side of the hedged position that the order opens or closes.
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
 * Sizes a market order. Spot takes an amount of the base coin or of the quote coin. A contract
 * takes a number of contracts.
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
 * The trigger as Bybit accepted it. For a spot order the condition is removed, because Bybit takes
 * no trigger direction on spot and reports none when the order is read.
 */
private fun Trigger.asAccepted(isSpot: Boolean): Trigger =
    if (isSpot) copy(condition = null) else this

/**
 * Adds the trigger to the order. For a contract, Bybit takes a direction and the kind of price to
 * watch. For spot it takes neither: the order is a stop order, which watches the last traded price
 * and fires when the price is reached.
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
                // The market's rules have already refused an order without a condition.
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
 * Bybit's own cursor, wrapped as the cursor that a listing returns. It names its [listing], so that
 * only the same listing accepts it again.
 */
@Serializable private data class NativeCursor(val listing: String, val native: String)

/** Wraps Bybit's cursor as a cursor of [listing]. Returns null if Bybit gave none. */
private fun String?.issuedBy(listing: String): String? =
    this?.takeIf { it.isNotBlank() }?.let { NativeCursor(listing, it).encodeCursor() }

/**
 * Unwraps Bybit's cursor from a cursor that [listing] issued. Any other cursor is refused with
 * [ErrorCodes.INVALID_REQUEST], so that Bybit only ever receives its own cursors.
 */
private fun String.nativeCursor(listing: String): String =
    decodeCursor<NativeCursor>().takeIf { it.listing == listing }?.native ?: throw notACursor()
