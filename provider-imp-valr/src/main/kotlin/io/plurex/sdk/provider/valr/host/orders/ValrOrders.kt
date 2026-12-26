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

/** How often, and how many times, a new order's status is asked for again while VALR has none. */
private val STATUS_RETRY_WAIT = 250.milliseconds
private const val STATUS_RETRIES = 10

/** VALR's words, which are its only sign, for an order it does not know, or does not know yet. */
private const val INVALID_ORDER = "Invalid Order"

/** VALR's words for an order that failed because the account could not fund it. */
private const val INSUFFICIENT_BALANCE = "Insufficient Balance"

/**
 * An account's orders and fills on VALR. An order's ID is the market's name and VALR's own ID
 * ([toOrderId]), and one that does not read as that is the ID of no order.
 *
 * VALR accepts an order and a cancel before it has acted on either, so each is followed by a read:
 * a new order's status says whether it was placed or failed, and an order's status before a cancel
 * says whether there is anything to cancel.
 */
class ValrOrders(
    private val client: ValrClientApi,
    private val markets: MarketCatalogue,
    private val clock: Clock = Clock.System,
) {

  /**
   * Places [order] exactly as it is stated, once it has passed the rules of its market, and reads
   * what became of it. An order VALR then reports failed is refused with the reason; one whose
   * outcome cannot be read is the order as accepted, pending.
   */
  suspend fun submit(credential: Credential.ApiKey, order: NewOrder): Order {
    val instrument = order.instrument
    markets.get(instrument).requireAccepts(order)
    val pair = instrument.toValrSymbol()
    // Spot has no reduce only: its markets offer none, so there is nothing to state.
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
   * VALR gives no sign of its own for a customer order ID that is already in use: it refuses the
   * order as it refuses any other. The ID has to be unique only among open orders, so a refused
   * order is a duplicate when an open order carries its ID. An order the account could not fund is
   * not looked up.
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
   * What became of the order VALR accepted as [nativeId], as [read] finds it. Once VALR has
   * accepted an order, a read that fails does not make the order one that was refused: it is
   * answered as accepted, pending, to be read again.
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
   * The order as VALR accepted it, which is its ID and no more. VALR's answer carries no time, so
   * the order has no time of its last change.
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
   * A limit or stop limit order once VALR shows it. While it works it is what was asked for, with
   * VALR's ID, time, state and what has traded; once closed it is what VALR's history says.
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
    if (status.orderStatusType == ValrStatusTypes.FAILED) {
      // One that failed after it had traded in part is no refusal: told so, a program would place
      // it again. VALR's history has the price it traded at.
      val hasTraded =
          status.remainingQuantity < status.originalQuantity &&
              client.orderHistorySummary(credential, status.orderId).averagePrice.signum() > 0
      if (!hasTraded) return Outcome.Failed(status.failedReason)
    }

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
            sizeTraded = status.originalQuantity - status.remainingQuantity,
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

  /** A market order, which VALR has in its history as soon as it has taken it. */
  private suspend fun taken(
      credential: Credential.ApiKey,
      order: NewOrder,
      nativeId: String,
  ): Outcome {
    val instrument = order.instrument
    val summary = client.orderHistorySummary(credential, nativeId)
    val traded = summary.originalQuantity - summary.remainingQuantity
    val hasTraded = traded.signum() > 0 && summary.averagePrice.signum() > 0
    if (summary.orderStatusType == ValrStatusTypes.FAILED && !hasTraded)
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
            averagePrice = summary.averagePrice.takeIf { hasTraded },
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
   * A new order's status. For a moment after it accepts an order VALR can answer that there is no
   * such order, so that answer is asked again, for up to two and a half seconds.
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

  /** Why an order VALR accepted and then reported failed was refused. */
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

  /** Each order asked for with its own read, since VALR reads one at a time. */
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

  /** By its status first, and then in the history, where an order VALR has closed stays. */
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
   * The order a status is of. A closed order is read from the history, which has its fees and
   * average price; VALR reports neither for a working order, so one that has partly traded takes
   * them from its own trades.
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

  /** The order's trades, from its pair's account trade history since it was created. */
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

  /** Every open order is one page, newest first: VALR lists them all at once. */
  suspend fun listOpen(
      credential: Credential.ApiKey,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> {
    val instrument = (scope as? OrdersScope.ByInstrument)?.instrument?.onValr()
    // No cursor was ever given out.
    if (cursor != null) throw notACursor()
    val pair = instrument?.toValrSymbol()
    val open = client.openOrders(credential).filter { pair == null || it.currencyPair == pair }
    // A pair VALR lists nowhere fails the listing: an open order is never left out.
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
   * VALR pages its history newest first by offset. The cursor pins the upper time bound of the
   * first page, so that orders closing during the walk cannot shift the later pages, and names the
   * query it was given out for, so that it is a cursor of no other. A bound is on when an order was
   * created, which is the time VALR's history is asked by.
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
            // VALR refuses excludeFailures and showZeroVolumeCancels beside statuses (its code
            // -12023).
            statuses = CLOSED_STATUSES)
    val instruments =
        if (instrument != null) emptyMap()
        else client.symbolsToInstrumentsCovering(history.map { it.currencyPair })
    val orders =
        history
            // An order of a type this host does not know costs that order, and never the page.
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
   * VALR lists the account's trades newest first: those of every pair by the ID of the last trade
   * seen, and those of one pair by offset. It does not list the trades of one order. A cursor is
   * read back only as one this listing gave out, so nothing else is sent to VALR as a trade's ID.
   */
  suspend fun listFills(
      credential: Credential.ApiKey,
      query: FillsQuery,
      cursor: String?,
  ): Page<Fill> =
      when (query) {
        FillsQuery.Global -> {
          val beforeId = cursor?.let { EVERY_FILL_CURSORS.decode(it).single() }
          val trades =
              client.accountTradeHistory(
                  credential = credential, limit = FILL_PAGE_SIZE, beforeId = beforeId)
          // A pair VALR lists nowhere fails the page: a fill is never dropped, nor its pair
          // guessed.
          val instruments = client.symbolsToInstrumentsCovering(trades.map { it.currencyPair })
          Page(
              items = trades.map { it.toFill(instruments.valrInstrument(it.currencyPair)) },
              nextCursor =
                  if (trades.size < FILL_PAGE_SIZE) null
                  else EVERY_FILL_CURSORS.encode(trades.last().id))
        }
        is FillsQuery.ByInstrument -> {
          val instrument = query.instrument.onValr()
          // The cursor names the market it was given out for, and is a cursor of no other.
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
   * Cancels one order. VALR accepts a cancel before it has looked for the order, and so answers one
   * of an order it has closed, or never held, as it answers any other. The order is therefore read
   * first: one that is not there is not found, and one that is closed is already closed.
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
   * Asks VALR to cancel an order that was open when it was last read. Should VALR answer that it
   * has no such order, the order is read again to say whether it closed meanwhile.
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
   * The state of the order named, or null when the account has no such order. By VALR's ID it is
   * looked for in the history too, where an order VALR has closed stays.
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

  /** A result for each identifier as it was given, in the order they were given. */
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
   * VALR cancels by the caller's ID only within a pair, so each order's pair is found among the
   * open orders. One that is not open there is not found: with no pair, VALR cannot be asked
   * whether it ever held it.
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
   * The open orders say which of the IDs can be cancelled at once; one that is not among them is
   * read on its own, to say whether it is closed or was never there.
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
                        "order with client order ID $clientId in $instrument",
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

  /** VALR cancels its orders and its conditional orders apart, in every pair or in one. */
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

/** One order as a cancel names it to VALR: in its pair, by VALR's ID or by the caller's. */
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

/** What became of an order VALR accepted: it holds it, or it failed it for [Failed.reason]. */
private sealed interface Outcome {
  class Held(val order: Order) : Outcome

  class Failed(val reason: String?) : Outcome
}

/** [read]'s answer, or null when VALR answers that it has no such order. */
private suspend fun <T : Any> orNoSuchOrder(read: suspend () -> T): T? =
    try {
      read()
    } catch (e: ExecutionHostException) {
      if (e.error.isNoSuchOrder()) null else throw e
    }

/**
 * VALR answers a call that names an order it does not know with a 404, which its client gives as
 * not found, or with a 400 whose only sign is the words "Invalid Order".
 */
private fun ExecutionError.isNoSuchOrder(): Boolean =
    code == ErrorCodes.ORDER_NOT_FOUND ||
        (code == ErrorCodes.REJECTED && nativeDescription?.contains(INVALID_ORDER) == true)

/** What was asked for as the type of the order accepted, with what VALR reports of its options. */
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
 * VALR's stop is a stop loss or a take profit by which way the price has to move for the order's
 * side: a buy that fires at or above the stop price is a stop loss, and one at or below it a take
 * profit; a sell is the other way about.
 */
private fun stopType(side: OrderSide, condition: TriggerCondition?): ValrStopType {
  val rising =
      when (condition) {
        TriggerCondition.REF_PRICE_GTE -> true
        TriggerCondition.REF_PRICE_LTE -> false
        // The market's rules have refused an order that states none before this.
        null ->
            throw valrError(
                ErrorCodes.VALIDATION_FAILED,
                "A trigger on an order you submit must state its condition")
      }
  return if ((side == OrderSide.BUY) == rising) ValrStopType.STOP_LOSS_LIMIT
  else ValrStopType.TAKE_PROFIT_LIMIT
}

private val CLOSED_ORDER_CURSORS = ListingCursors("closed-orders", 3)
private val EVERY_FILL_CURSORS = ListingCursors("fills", 1)
private val MARKET_FILL_CURSORS = ListingCursors("fills-in-market", 2)

/** What a listing of every market has where one of a single market has the market's name. */
private const val EVERY_MARKET = "*"

/** What a listing with no bound before, or none after, has where a bounded one has the time. */
private const val NO_BOUND = "-"

/**
 * Where a walk through the closed orders stands: how many were read, up to which time, and of which
 * [listing], the market and the bounds the walk began with.
 */
private data class ClosedOrderCursor(val skip: Int, val upper: Instant, val listing: String) {
  fun encode(): String =
      CLOSED_ORDER_CURSORS.encode(skip.toString(), upper.toEpochMilliseconds().toString(), listing)
}

/** The cursor of a walk through [listing]; one given out for another listing is none of its. */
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
