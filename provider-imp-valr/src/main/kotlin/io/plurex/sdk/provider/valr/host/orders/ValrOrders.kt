package io.plurex.sdk.provider.valr.host.orders

import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Fill
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.ListingCursors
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
import io.plurex.sdk.execution.TimeBound
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.cancelEach
import io.plurex.sdk.execution.cancelResult
import io.plurex.sdk.execution.each
import io.plurex.sdk.execution.inOrderGiven
import io.plurex.sdk.execution.isClosed
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.notACursor
import io.plurex.sdk.execution.orderAlreadyClosed
import io.plurex.sdk.execution.orderNotFound
import io.plurex.sdk.execution.requireAccepts
import io.plurex.sdk.execution.toCursorCount
import io.plurex.sdk.execution.toCursorMillis
import io.plurex.sdk.execution.words
import io.plurex.sdk.provider.valr.client.ValrAccountTrade
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.ValrLimitOrderNew
import io.plurex.sdk.provider.valr.client.ValrMarketOrderNew
import io.plurex.sdk.provider.valr.client.ValrOrderRequest
import io.plurex.sdk.provider.valr.client.ValrStatusOrder
import io.plurex.sdk.provider.valr.client.ValrStatusTypes
import io.plurex.sdk.provider.valr.client.ValrStopLimitOrderNew
import io.plurex.sdk.provider.valr.client.ValrStopType
import io.plurex.sdk.provider.valr.client.ValrTimeInForce
import io.plurex.sdk.provider.valr.client.symbolsToInstrumentsCovering
import io.plurex.sdk.provider.valr.client.toValrSide
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.client.valrInstrument
import io.plurex.sdk.provider.valr.host.ValrNewestFirst
import io.plurex.sdk.provider.valr.onValr
import io.plurex.sdk.provider.valr.toValrSymbol
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

private const val FILL_PAGE_SIZE = 100
private const val CLOSED_ORDER_PAGE_SIZE = 100
private val CLOSED_STATUSES = listOf("FILLED", "CANCELLED", "FAILED")

/** How long to wait between reads of a new order's status, and how many times to retry. */
private val STATUS_RETRY_WAIT = 250.milliseconds
private const val STATUS_RETRIES = 10

/**
 * VALR's message for an order that it does not know, or does not know yet. It has no separate code.
 */
private const val INVALID_ORDER = "Invalid Order"

/** VALR's message for an order that failed because the account could not fund it. */
private const val INSUFFICIENT_BALANCE = "Insufficient Balance"

/**
 * An account's orders and fills on VALR. An order ID consists of the market's name and VALR's own
 * ID ([toOrderId]). An ID in any other form matches no order.
 *
 * VALR accepts an order or a cancel before it has acted on it, so an extra read is needed for each.
 * After a new order, its status shows whether it was placed or failed. Before a cancel, the order's
 * status shows whether there is anything to cancel.
 */
class ValrOrders(
    private val client: ValrClientApi,
    private val markets: MarketCatalogue,
    private val clock: Clock = Clock.System,
) {

  /**
   * Checks [order] against the rules of its market, places it unchanged, and then reads the result.
   * If VALR reports that the order failed, this throws with the reason. If the result cannot be
   * read, the accepted order is returned as pending.
   */
  suspend fun submit(credential: Credential.ApiKey, order: NewOrder): Order {
    val instrument = order.instrument
    markets.get(instrument).requireAccepts(order)
    val pair = instrument.toValrSymbol()
    // Spot markets do not offer reduce only, so it is not sent.
    val reduceOnly = if (instrument.type == InstrumentType.PERP) order.reduceOnly else null
    return when (val type = order.type) {
      is NewOrder.Limit -> {
        val created =
            placing(credential, order) {
              client.submitLimitOrder(
                  credential,
                  ValrLimitOrderNew(
                      side = order.side.toValrSide(),
                      quantity = type.size,
                      price = type.price,
                      pair = pair,
                      postOnly = type.postOnly,
                      customerOrderId = order.clientOrderId,
                      timeInForce = type.timeInForce.toValr(),
                      reduceOnly = reduceOnly,
                      allowMargin = null))
            }
        accepted(credential, order, created.anyId) { resting(credential, order, created.anyId) }
      }
      is NewOrder.TriggerLimit -> {
        val created =
            placing(credential, order) {
              client.submitStopLimitOrder(
                  credential,
                  ValrStopLimitOrderNew(
                      side = order.side.toValrSide(),
                      quantity = type.size,
                      price = type.price,
                      stopPrice = type.trigger.price,
                      pair = pair,
                      type = stopType(order.side, type.trigger.condition),
                      customerOrderId = order.clientOrderId,
                      timeInForce = type.timeInForce.toValr(),
                      reduceOnly = reduceOnly,
                      allowMargin = null))
            }
        accepted(credential, order, created.anyId) { resting(credential, order, created.anyId) }
      }
      is NewOrder.Market -> {
        val created =
            placing(credential, order) {
              client.submitMarketOrder(
                  credential,
                  ValrMarketOrderNew(
                      pair = pair,
                      side = order.side.toValrSide(),
                      baseAmount = (type.sizing as? MarketSizing.Size)?.size,
                      quoteAmount = (type.sizing as? MarketSizing.Notional)?.notional,
                      customerOrderId = order.clientOrderId,
                      timeInForce =
                          when (type.timeInForce) {
                            MarketOrderTif.IOC -> ValrTimeInForce.IOC
                            MarketOrderTif.FOK -> ValrTimeInForce.FOK
                          },
                      reduceOnly = reduceOnly,
                      allowMargin = null))
            }
        accepted(credential, order, created.anyId) { taken(credential, order, created.anyId) }
      }
      is NewOrder.TriggerMarket ->
          throw valrError(ErrorCodes.NOT_SUPPORTED, "VALR does not accept trigger market orders")
    }
  }

  /**
   * VALR refuses a customer order ID that is already in use with the same error as any other
   * refusal. The ID must be unique only among open orders. A refused order is therefore reported as
   * a duplicate if an open order has the same ID. The open orders are not read if the refusal was
   * for lack of funds.
   */
  private suspend fun <T> placing(
      credential: Credential.ApiKey,
      order: NewOrder,
      place: suspend () -> T,
  ): T =
      try {
        place()
      } catch (e: ExecutionHostException) {
        val clientOrderId = order.clientOrderId
        if (e.error.code == ErrorCodes.REJECTED &&
            clientOrderId != null &&
            hasOpenOrder(credential, clientOrderId))
            throw ExecutionHostException(
                duplicate(clientOrderId)
                    .copy(
                        nativeCode = e.error.nativeCode,
                        nativeDescription = e.error.nativeDescription),
                e)
        throw e
      }

  /**
   * The result of the order that VALR accepted as [nativeId], from [read]. If the read fails, the
   * order is still an accepted order and not a refused one. It is then returned as pending, and the
   * caller can read it again.
   */
  private suspend fun accepted(
      credential: Credential.ApiKey,
      order: NewOrder,
      nativeId: String,
      read: suspend () -> Outcome,
  ): Order {
    val outcome =
        try {
          read()
        } catch (e: ExecutionHostException) {
          null
        }
    return when (outcome) {
      null -> pending(order, nativeId)
      is Outcome.Held -> outcome.order
      is Outcome.Failed -> throw failed(credential, order, outcome.reason)
    }
  }

  /**
   * The order as VALR accepted it. VALR's answer has only an ID and no time, so the order has no
   * time of last change.
   */
  private fun pending(order: NewOrder, nativeId: String): Order =
      Order(
          id = nativeId.toOrderId(order.instrument),
          createdAt = clock.now(),
          side = order.side,
          instrument = order.instrument,
          state = OrderState.PENDING,
          sizeTraded = BigDecimal.ZERO,
          clientOrderId = order.clientOrderId,
          origin = OrderOrigin.User,
          type = order.type.asAccepted(postOnly = null),
      )

  /**
   * A limit or stop limit order, once VALR shows it. While it works, it has the requested values
   * with VALR's ID, time, state and traded size. Once it is closed, it is read from VALR's history.
   */
  private suspend fun resting(
      credential: Credential.ApiKey,
      order: NewOrder,
      nativeId: String,
  ): Outcome {
    val instrument = order.instrument
    val status =
        statusOnceShown(
            credential, ValrOrderRequest(pair = instrument.toValrSymbol(), orderId = nativeId))
    // An order that failed after it had partly traded is not reported as a refusal, because a
    // program would then place it again.
    val traded = status.originalQuantity - status.remainingQuantity
    if (status.orderStatusType == ValrStatusTypes.FAILED && traded.signum() <= 0)
        return Outcome.Failed(status.failedReason)

    val state = status.orderStatusType.toOrderState()
    val options = options(status.orderType, instrument)
    val shown =
        Order(
            id = status.orderId.toOrderId(instrument),
            createdAt = valrInstant(status.orderCreatedAt),
            updatedAt = valrUpdatedAt(status.orderUpdatedAt),
            side = order.side,
            instrument = instrument,
            state = state,
            sizeTraded = traded,
            clientOrderId = order.clientOrderId,
            origin = OrderOrigin.User,
            reduceOnly = options.reduceOnly,
            type = order.type.asAccepted(options.postOnly),
        )
    if (!state.isClosed()) return Outcome.Held(shown)
    val closed =
        try {
          client.orderHistorySummary(credential, status.orderId).toOrder(instrument)
        } catch (e: ExecutionHostException) {
          null
        }
    return Outcome.Held(closed?.copy(origin = OrderOrigin.User) ?: shown)
  }

  /** A market order. It is in VALR's history as soon as VALR has accepted it. */
  private suspend fun taken(
      credential: Credential.ApiKey,
      order: NewOrder,
      nativeId: String,
  ): Outcome {
    val instrument = order.instrument
    val summary = client.orderHistorySummary(credential, nativeId)
    val traded = summary.originalQuantity - summary.remainingQuantity
    if (summary.orderStatusType == ValrStatusTypes.FAILED && traded.signum() <= 0)
        return Outcome.Failed(summary.failedReason)
    return Outcome.Held(
        Order(
            id = summary.orderId.toOrderId(instrument),
            createdAt = valrInstant(summary.orderCreatedAt),
            updatedAt = valrUpdatedAt(summary.orderUpdatedAt),
            side = order.side,
            instrument = instrument,
            state = summary.orderStatusType.toOrderState(),
            sizeTraded = traded,
            averagePrice = summary.averagePrice.takeIf { traded.signum() > 0 && it.signum() > 0 },
            totalFees = summary.fees(),
            clientOrderId = order.clientOrderId,
            origin = OrderOrigin.User,
            reduceOnly = options(summary.orderType, instrument).reduceOnly,
            type =
                Order.Market(
                    sizing = valrMarketSizing(summary.originalPrice, summary.originalQuantity)),
        ))
  }

  /**
   * The status of a new order. For a moment after accepting an order, VALR can answer that the
   * order does not exist. The read is therefore retried, for up to two and a half seconds.
   */
  private suspend fun statusOnceShown(
      credential: Credential.ApiKey,
      request: ValrOrderRequest,
  ): ValrStatusOrder {
    repeat(STATUS_RETRIES) {
      try {
        return client.orderStatus(credential, request)
      } catch (e: ExecutionHostException) {
        if (!e.error.isNoSuchOrder()) throw e
      }
      delay(STATUS_RETRY_WAIT)
    }
    return client.orderStatus(credential, request)
  }

  /** The error for an order that VALR accepted and then reported as failed. */
  private suspend fun failed(
      credential: Credential.ApiKey,
      order: NewOrder,
      reason: String?,
  ): ExecutionHostException {
    val words = reason?.takeIf { it.isNotBlank() }
    val clientOrderId = order.clientOrderId
    val error =
        when {
          words?.contains(INSUFFICIENT_BALANCE) == true ->
              ExecutionError(ErrorCodes.INSUFFICIENT_FUNDS, "VALR found insufficient balance")
          clientOrderId != null && hasOpenOrder(credential, clientOrderId) ->
              duplicate(clientOrderId)
          else -> ExecutionError(ErrorCodes.REJECTED, "VALR reported the order as failed")
        }
    return ExecutionHostException(error.copy(nativeDescription = words))
  }

  private suspend fun hasOpenOrder(credential: Credential.ApiKey, clientOrderId: String): Boolean =
      try {
        client.openOrders(credential).any { it.customerOrderId == clientOrderId }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        false
      }

  suspend fun get(credential: Credential.ApiKey, order: OrderIdentifier): Order =
      find(credential, order) ?: throw ExecutionHostException(orderNotFound(order.words()))

  /** Reads each order in a separate request, because VALR reads one at a time. */
  suspend fun getSeveral(credential: Credential.ApiKey, orders: OrderIdentifiers): List<Order> =
      orders.each().mapNotNull { (_, order) -> find(credential, order) }

  internal suspend fun find(credential: Credential.ApiKey, order: OrderIdentifier): Order? =
      when (order) {
        is OrderIdentifier.ById -> parseOrderId(order.orderId)?.let { findById(credential, it) }
        is OrderIdentifier.ByClientOrderIdForInstrument -> {
          val instrument = order.instrument.onValr()
          orNoSuchOrder {
                client.orderStatusByCustomerOrderId(credential, instrument, order.clientOrderId)
              }
              ?.let { read(credential, it, instrument) }
        }
        is OrderIdentifier.ByClientOrderId -> throw byClientOrderIdAlone("reading an order")
      }

  /** Reads the status first, and then the history, where closed orders remain. */
  private suspend fun findById(credential: Credential.ApiKey, id: ValrOrderId): Order? {
    val pair = id.instrument.toValrSymbol()
    val status = orNoSuchOrder {
      client.orderStatus(credential, ValrOrderRequest(pair = pair, orderId = id.nativeId))
    }
    if (status != null) return read(credential, status, id.instrument)
    val summary =
        orNoSuchOrder { client.orderHistorySummary(credential, id.nativeId) }
            ?.takeIf { it.currencyPair == pair } ?: return null
    return summary.toOrder(id.instrument) ?: throw unknownType(summary.orderType)
  }

  /**
   * The full order for a status. A closed order is read from the history, which has its fees and
   * average price. VALR does not report those for a working order. If a working order has partly
   * traded, they are worked out from its trades.
   */
  private suspend fun read(
      credential: Credential.ApiKey,
      status: ValrStatusOrder,
      instrument: Instrument,
  ): Order {
    if (status.orderStatusType.toOrderState().isClosed()) {
      orNoSuchOrder { client.orderHistorySummary(credential, status.orderId) }
          ?.toOrder(instrument)
          ?.let {
            return it
          }
    }
    return withLiveTrades(
        credential, status.toOrder(instrument) ?: throw unknownType(status.orderType))
  }

  internal suspend fun withLiveTrades(credential: Credential.ApiKey, order: Order): Order =
      if (order.state.isClosed() || order.sizeTraded.signum() == 0) order
      else order.withTrades(orderTrades(credential, order))

  /**
   * The order's trades, from the account's trade history for its pair since the order was created.
   */
  internal suspend fun orderTrades(
      credential: Credential.ApiKey,
      order: Order,
  ): List<ValrAccountTrade> {
    val nativeId = parseOrderId(order.id)?.nativeId ?: return emptyList()
    return buildList {
      var skip = 0
      do {
        val page =
            client.accountTradeHistory(
                credential = credential,
                market = order.instrument,
                skip = skip,
                limit = FILL_PAGE_SIZE,
                startTime = order.createdAt)
        addAll(page.filter { it.orderId == nativeId })
        skip += page.size
      } while (page.size == FILL_PAGE_SIZE)
    }
  }

  /** All open orders on one page, newest first. VALR lists them all at once. */
  suspend fun listOpen(
      credential: Credential.ApiKey,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> {
    val instrument = (scope as? OrdersScope.ByInstrument)?.instrument?.onValr()
    // This listing never issues a cursor.
    if (cursor != null) throw notACursor()
    val pair = instrument?.toValrSymbol()
    val open = client.openOrders(credential).filter { pair == null || it.currencyPair == pair }
    // A pair that VALR does not list fails the listing, so that an open order is never left out.
    val instruments =
        if (instrument != null) emptyMap()
        else client.symbolsToInstrumentsCovering(open.map { it.currencyPair })
    val orders =
        open
            .map { it.toOrder(instrument ?: instruments.valrInstrument(it.currencyPair)) }
            .map { withLiveTrades(credential, it) }
            .sortedByDescending { it.createdAt }
    return Page(orders)
  }

  /**
   * VALR pages its history by offset, newest first. The cursor keeps the upper time bound of the
   * first page, so that orders that close between pages do not shift the later pages. It also names
   * its query, so that another query cannot use it. A time bound applies to when an order was
   * created, because VALR queries its history by that time.
   */
  suspend fun listClosed(
      credential: Credential.ApiKey,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> {
    val instrument = (query.scope as? OrdersScope.ByInstrument)?.instrument?.onValr()
    val after = (query.bound as? TimeBound.After)?.after
    val before = (query.bound as? TimeBound.Before)?.before
    val listing =
        listOf(
                instrument?.name() ?: EVERY_MARKET,
                before?.toEpochMilliseconds() ?: NO_BOUND,
                after?.toEpochMilliseconds() ?: NO_BOUND)
            .joinToString(" ")
    val position =
        cursor?.toClosedOrderCursor(listing) ?: ClosedOrderCursor(0, before ?: clock.now(), listing)
    val history =
        client.orderHistory(
            credential = credential,
            market = instrument,
            skip = position.skip,
            limit = CLOSED_ORDER_PAGE_SIZE,
            startTime = after,
            endTime = position.upper,
            // VALR refuses excludeFailures and showZeroVolumeCancels together with statuses (code
            // -12023).
            statuses = CLOSED_STATUSES)
    val instruments =
        if (instrument != null) emptyMap()
        else client.symbolsToInstrumentsCovering(history.map { it.currencyPair })
    val orders =
        history
            // An order of a type that this host does not know is left out, so that it does not fail
            // the page.
            .mapNotNull { it.toOrder(instrument ?: instruments.valrInstrument(it.currencyPair)) }
            .filter { it.state.isClosed() }
            .filter { after == null || it.createdAt >= after }
            .filter { it.createdAt <= position.upper }
    val next =
        if (history.size < CLOSED_ORDER_PAGE_SIZE) null
        else position.copy(skip = position.skip + history.size).encode()
    return Page(orders, next)
  }

  /**
   * VALR lists the account's trades newest first. The trades of all pairs are paged by time, and
   * those of one pair by offset. VALR cannot list the trades of one order.
   */
  suspend fun listFills(
      credential: Credential.ApiKey,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> =
      when (query) {
        FillsQuery.Global -> {
          val start = EVERY_FILL_PAGES.start(cursor)
          val trades =
              client.accountTradeHistory(
                  credential = credential,
                  limit = FILL_PAGE_SIZE,
                  skip = start.skip,
                  endTime = start.endTime)
          // A pair that VALR does not list fails the page. A fill is never dropped, and its pair is
          // never guessed.
          val instruments = client.symbolsToInstrumentsCovering(trades.map { it.currencyPair })
          Page(
              items = trades.map { it.toFill(instruments.valrInstrument(it.currencyPair)) },
              nextCursor =
                  if (trades.size < FILL_PAGE_SIZE) null
                  else EVERY_FILL_PAGES.next(start, trades.map { valrInstant(it.tradedAt) }))
        }
        is FillsQuery.ByInstrument -> {
          val instrument = query.instrument.onValr()
          // The cursor names its market, so that it cannot be used for another one.
          val skip =
              cursor?.let {
                val (market, read) = MARKET_FILL_CURSORS.decode(it)
                if (market != instrument.name()) throw notACursor()
                read.toCursorCount()
              } ?: 0
          val trades =
              client.accountTradeHistory(
                  credential = credential, market = instrument, skip = skip, limit = FILL_PAGE_SIZE)
          Page(
              items = trades.map { it.toFill(instrument) },
              nextCursor =
                  if (trades.size < FILL_PAGE_SIZE) null
                  else
                      MARKET_FILL_CURSORS.encode(
                          instrument.name(), (skip + trades.size).toString()))
        }
        is FillsQuery.ByOrderId ->
            throw valrError(ErrorCodes.NOT_SUPPORTED, "VALR does not list the fills of one order")
      }

  /**
   * Cancels one order. VALR accepts a cancel before it looks for the order, so it gives the same
   * answer for a closed or unknown order as for any other. The order is therefore read first, to
   * report an order that does not exist or is already closed.
   */
  suspend fun cancel(credential: Credential.ApiKey, order: OrderIdentifier) {
    when (order) {
      is OrderIdentifier.ById -> {
        val id =
            parseOrderId(order.orderId)
                ?: throw ExecutionHostException(orderNotFound(order.words()))
        cancelHeld(credential, Named(order.words(), id.instrument, orderId = id.nativeId))
      }
      is OrderIdentifier.ByClientOrderIdForInstrument ->
          cancelHeld(
              credential,
              Named(order.words(), order.instrument.onValr(), clientOrderId = order.clientOrderId))
      is OrderIdentifier.ByClientOrderId ->
          when (val result = cancelByClientIds(credential, listOf(order.clientOrderId)).single()) {
            is CancelResult.Accepted -> Unit
            is CancelResult.Failed -> throw ExecutionHostException(result.error)
          }
    }
  }

  private suspend fun cancelHeld(credential: Credential.ApiKey, order: Named) {
    val state = stateOf(credential, order)
    when {
      state == null -> throw ExecutionHostException(orderNotFound(order.words))
      state.isClosed() -> throw ExecutionHostException(orderAlreadyClosed(order.words, state))
      else -> sendCancel(credential, order)
    }
  }

  /**
   * Asks VALR to cancel an order that was open when it was last read. If VALR answers that there is
   * no such order, the order is read again to find out whether it has closed since.
   */
  private suspend fun sendCancel(credential: Credential.ApiKey, order: Named) {
    try {
      client.cancelOrder(credential, order.request())
    } catch (e: ExecutionHostException) {
      if (!e.error.isNoSuchOrder()) throw e
      val state =
          try {
            stateOf(credential, order)
          } catch (unread: ExecutionHostException) {
            null
          }
      val error =
          if (state != null && state.isClosed()) orderAlreadyClosed(order.words, state)
          else orderNotFound(order.words)
      throw ExecutionHostException(
          error.copy(
              nativeCode = e.error.nativeCode, nativeDescription = e.error.nativeDescription),
          e)
    }
  }

  /**
   * The state of the order, or null if the account has no such order. If the order is named by
   * VALR's ID, the history is searched too, because closed orders remain there.
   */
  private suspend fun stateOf(credential: Credential.ApiKey, order: Named): OrderState? {
    val request = order.request()
    val orderId =
        order.orderId
            ?: return orNoSuchOrder {
                  client.orderStatusByCustomerOrderId(
                      credential, order.instrument, checkNotNull(order.clientOrderId))
                }
                ?.orderStatusType
                ?.toOrderState()
    orNoSuchOrder { client.orderStatus(credential, request) }
        ?.let {
          return it.orderStatusType.toOrderState()
        }
    return orNoSuchOrder { client.orderHistorySummary(credential, orderId) }
        ?.takeIf { it.currencyPair == request.pair }
        ?.orderStatusType
        ?.toOrderState()
  }

  /** One result for each identifier, in the order given and named as the caller named it. */
  suspend fun cancelSeveral(
      credential: Credential.ApiKey,
      orders: OrderIdentifiers,
  ): List<CancelResult> =
      when (orders) {
        is OrderIdentifiers.ByIds ->
            orders.orderIds.inOrderGiven(
                coroutineScope {
                  orders.orderIds
                      .distinct()
                      .map { id ->
                        async { cancelResult(id) { cancel(credential, OrderIdentifier.ById(id)) } }
                      }
                      .awaitAll()
                })
        is OrderIdentifiers.ByClientOrderIds -> cancelByClientIds(credential, orders.clientOrderIds)
        is OrderIdentifiers.ByClientOrderIdsForInstrument ->
            cancelByClientIdsIn(credential, orders.instrument.onValr(), orders.clientOrderIds)
      }

  /**
   * VALR cancels by customer order ID only within a pair, so the pair of each order is found among
   * the open orders. An order that is not open is reported as not found. Without its pair, VALR
   * cannot be asked whether the order ever existed.
   */
  private suspend fun cancelByClientIds(
      credential: Credential.ApiKey,
      clientIds: List<String>,
  ): List<CancelResult> {
    if (clientIds.isEmpty()) return emptyList()
    val named = clientIds.toSet()
    val open = client.openOrders(credential).filter { it.customerOrderId in named }
    val instruments = client.symbolsToInstrumentsCovering(open.map { it.currencyPair })
    val openByClientId = open.associateBy { it.customerOrderId }
    val results = coroutineScope {
      clientIds
          .distinct()
          .map { clientId ->
            async {
              cancelResult(clientId) {
                val words = "order with client order ID $clientId"
                val held =
                    openByClientId[clientId] ?: throw ExecutionHostException(orderNotFound(words))
                sendCancel(
                    credential,
                    Named(
                        words,
                        instruments.valrInstrument(held.currencyPair),
                        clientOrderId = clientId))
              }
            }
          }
          .awaitAll()
    }
    return clientIds.inOrderGiven(results)
  }

  /**
   * The open orders show which of the IDs can be cancelled at once. Any other ID is read
   * separately, to find out whether the order is closed or never existed.
   */
  private suspend fun cancelByClientIdsIn(
      credential: Credential.ApiKey,
      instrument: Instrument,
      clientIds: List<String>,
  ): List<CancelResult> {
    if (clientIds.isEmpty()) return emptyList()
    val pair = instrument.toValrSymbol()
    val open =
        client
            .openOrders(credential)
            .filter { it.currencyPair == pair }
            .mapNotNull { it.customerOrderId }
            .toSet()
    val results = coroutineScope {
      clientIds
          .distinct()
          .map { clientId ->
            async {
              cancelResult(clientId) {
                val order =
                    Named(
                        "order with client order ID $clientId in ${instrument.name()}",
                        instrument,
                        clientOrderId = clientId)
                if (clientId in open) sendCancel(credential, order)
                else cancelHeld(credential, order)
              }
            }
          }
          .awaitAll()
    }
    return clientIds.inOrderGiven(results)
  }

  /**
   * VALR has separate cancels for ordinary and conditional orders, for every pair or for one pair.
   */
  suspend fun cancelAll(credential: Credential.ApiKey, scope: OrdersScope) {
    when (scope) {
      OrdersScope.Global ->
          cancelEach(
              listOf(
                  suspend { client.cancelAllOrders(credential).let {} },
                  suspend { client.cancelAllConditionalOrders(credential).let {} }))
      is OrdersScope.ByInstrument -> {
        val instrument = scope.instrument.onValr()
        cancelEach(
            listOf(
                suspend { client.cancelAllOrdersForPair(credential, instrument).let {} },
                suspend {
                  client.cancelAllConditionalOrdersForPair(credential, instrument).let {}
                }))
      }
    }
  }
}

/** One order to cancel: its pair, and either VALR's ID or the customer order ID. */
private class Named(
    val words: String,
    val instrument: Instrument,
    val orderId: String? = null,
    val clientOrderId: String? = null,
) {
  fun request() =
      ValrOrderRequest(
          pair = instrument.toValrSymbol(), orderId = orderId, customerOrderId = clientOrderId)
}

/**
 * The result of an order that VALR accepted: VALR has the order, or failed it for [Failed.reason].
 */
private sealed interface Outcome {
  class Held(val order: Order) : Outcome

  class Failed(val reason: String?) : Outcome
}

/** The result of [read], or null if VALR answers that it has no such order. */
private suspend fun <T : Any> orNoSuchOrder(read: suspend () -> T): T? =
    try {
      read()
    } catch (e: ExecutionHostException) {
      if (e.error.isNoSuchOrder()) null else throw e
    }

/**
 * Whether the error means that VALR does not know the order. VALR answers either with a 404, which
 * its client reports as not found, or with a 400 whose message contains "Invalid Order".
 */
private fun ExecutionError.isNoSuchOrder(): Boolean =
    code == ErrorCodes.ORDER_NOT_FOUND ||
        (code == ErrorCodes.REJECTED && nativeDescription?.contains(INVALID_ORDER) == true)

/**
 * The requested order type as the type of an accepted order, with the options that VALR reports.
 */
private fun NewOrder.Type.asAccepted(postOnly: Boolean?): Order.Type =
    when (this) {
      is NewOrder.Limit -> Order.Limit(size, price, postOnly = postOnly)
      is NewOrder.Market -> Order.Market(sizing)
      is NewOrder.TriggerLimit -> Order.TriggerLimit(size, price, trigger, postOnly = postOnly)
      is NewOrder.TriggerMarket -> Order.TriggerMarket(sizing, trigger)
    }

private fun LimitOrderTif.toValr(): ValrTimeInForce =
    when (this) {
      LimitOrderTif.GTC -> ValrTimeInForce.GTC
      LimitOrderTif.IOC -> ValrTimeInForce.IOC
      LimitOrderTif.FOK -> ValrTimeInForce.FOK
    }

/**
 * VALR distinguishes a stop loss from a take profit. A buy that fires at or above the stop price is
 * a stop loss, and a buy that fires at or below it is a take profit. For a sell it is the opposite.
 */
private fun stopType(side: OrderSide, condition: TriggerCondition?): ValrStopType {
  val rising =
      when (condition) {
        TriggerCondition.REF_PRICE_GTE -> true
        TriggerCondition.REF_PRICE_LTE -> false
        // The market's rules have already refused an order without a condition.
        null ->
            throw valrError(
                ErrorCodes.VALIDATION_FAILED,
                "A trigger on an order you submit must state its condition")
      }
  return if ((side == OrderSide.BUY) == rising) ValrStopType.STOP_LOSS_LIMIT
  else ValrStopType.TAKE_PROFIT_LIMIT
}

private val CLOSED_ORDER_CURSORS = ListingCursors("closed-orders", 3)
private val EVERY_FILL_PAGES = ValrNewestFirst("fills")
private val MARKET_FILL_CURSORS = ListingCursors("fills-in-market", 2)

/** Takes the place of the market's name in a cursor for all markets. */
private const val EVERY_MARKET = "*"

/** Takes the place of a time in a cursor whose query has no bound before or no bound after. */
private const val NO_BOUND = "-"

/**
 * The position in a listing of closed orders: how many orders were read, and up to which time.
 * [listing] identifies the market and the time bounds of the query.
 */
private data class ClosedOrderCursor(val skip: Int, val upper: Instant, val listing: String) {
  fun encode(): String =
      CLOSED_ORDER_CURSORS.encode(skip.toString(), upper.toEpochMilliseconds().toString(), listing)
}

/** Decodes a cursor of [listing]. A cursor of another listing is refused. */
private fun String.toClosedOrderCursor(listing: String): ClosedOrderCursor {
  val (skip, upper, of) = CLOSED_ORDER_CURSORS.decode(this)
  if (of != listing) throw notACursor()
  return ClosedOrderCursor(
      skip.toCursorCount(), Instant.fromEpochMilliseconds(upper.toCursorMillis()), listing)
}

private fun duplicate(clientOrderId: String): ExecutionError =
    ExecutionError(
        ErrorCodes.DUPLICATE_CLIENT_ORDER_ID,
        "An open order already has the client order ID $clientOrderId")

private fun unknownType(type: String): ExecutionHostException =
    valrError(ErrorCodes.UPSTREAM_FAILURE, "VALR reported an order with an unknown type: $type")

private fun byClientOrderIdAlone(what: String): ExecutionHostException =
    valrError(
        ErrorCodes.NOT_SUPPORTED,
        "VALR does not support $what by its client order ID unless you name its market")
