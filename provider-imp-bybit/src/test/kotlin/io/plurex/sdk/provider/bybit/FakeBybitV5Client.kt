package io.plurex.sdk.provider.bybit

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.bybit.client.*
import java.math.BigDecimal
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Bybit's client with no Bybit behind it. It answers the reads the markets and the portfolio make
 * with what a test sets, and holds orders as a small Bybit would: an order placed is held, found,
 * listed and cancelled, and an order it does not hold, or holds closed, is refused with the code
 * Bybit refuses it with, as is a second open order with one orderLinkId. It keeps the settings it
 * is asked to make, serves a transaction log in windows as Bybit does, and has for a private stream
 * whatever feed a test gives it, of which [pushingFeed] pushes each order as it is placed and as it
 * is cancelled. It counts the calls it gets, and has no answer for anything else.
 *
 * Given an [account], it trades: the wallet, the positions and the settings are that account's, an
 * order the account cannot fund is refused, and an order that is a market order or is priced
 * through the account's book fills at once, with its execution, its rows of the transaction log and
 * a push of the order as filled.
 */
class FakeBybitV5Client : BybitV5ClientApi {
  var instruments: Map<BybitProductType, List<BybitInstrument>> = emptyMap()

  /** The cached symbols of each category, and what a reload of them gives. */
  var symbols: Map<BybitProductType, Map<String, Instrument>> = emptyMap()
  var refreshedSymbols: Map<BybitProductType, Map<String, Instrument>>? = null

  /** What Bybit still describes of the markets it no longer lists. */
  var delisted: Map<Pair<BybitProductType, String>, Instrument> = emptyMap()

  var accountInfo: () -> BybitV5AccountInfo = { error("No account info was set") }
  var walletBalances: () -> List<BybitV5WalletBalance> = { emptyList() }
  var positions:
      (category: BybitProductType, symbol: String?, settleCoin: String?) -> List<BybitV5Position> =
      { _, _, _ ->
        emptyList()
      }

  /**
   * The account orders trade on. Null, nothing trades: the wallet and the positions are what a test
   * sets, and a market order is held as filled with nothing traded.
   */
  var account: FakeBybitAccount? = null

  /** Gives the fake an account that trades at [book], holding [coins]. */
  fun trading(book: FakeBook, coins: Map<String, String>): FakeBybitAccount =
      FakeBybitAccount(book, coins) { category, symbol ->
            instruments[category].orEmpty().first { it.symbol == symbol }
          }
          .also { account = it }

  /** The key of the one account there is; any other is rejected. Null takes every key. */
  var accountKey: String? = null

  /** The orders held, each under the category it is listed in. A test may put orders here. */
  val orders = mutableListOf<BybitV5Order>()

  /** The IDs of orders Bybit goes on listing among its working orders though they have closed. */
  val listedOnceClosed = mutableSetOf<String>()

  /** The executions held, by category. */
  var executions: Map<BybitProductType, List<BybitV5Execution>> = emptyMap()

  /** The most open orders a page holds. */
  var openOrderPageSize = 50

  /** The time an order placed here is created at. */
  var now: () -> Long = System::currentTimeMillis

  /** Called with each order call's name and request before it is answered, to fail it. */
  var before: (call: String, request: Any?) -> Unit = { _, _ -> }

  /** Every call made, by name. */
  val calls = mutableListOf<String>()
  val refreshes = mutableListOf<BybitProductType>()

  /** What was asked of each order command, whether or not it was then refused. */
  val placed = mutableListOf<BybitV5NewOrder>()
  val cancels = mutableListOf<BybitV5CancelOrder>()
  val batchCancels = mutableListOf<BybitV5BatchCancelOrderRequest>()
  val cancelAlls = mutableListOf<BybitV5CancelAllOrders>()

  /** The windows the histories were asked for, as category, start and end. */
  val historyWindows = mutableListOf<Triple<BybitProductType, Long?, Long?>>()

  /** The settings asked for, whether or not they were then refused. */
  val leverageSets = mutableListOf<BybitLeverageSet>()
  val positionModeSets = mutableListOf<PositionModeSet>()

  /** The rows of the transaction log, in any order, and the most of them a page holds. */
  var transactionLog: List<BybitV5TransactionLogEntry> = emptyList()
  var transactionLogPageSize = 50

  /** What the private stream of an account delivers, from when it is collected. */
  var accountFeed: () -> Flow<NativeFeedSignal<BybitV5AccountSubMessage>> = {
    error("No account feed was set")
  }

  /** The orders held that are still working. */
  fun working(): List<BybitV5Order> = orders.filter { it.isOpen() }

  private val feeds = mutableListOf<Channel<NativeFeedSignal<BybitV5AccountSubMessage>>>()

  /**
   * A private stream that is live as soon as it is collected, and then pushes each order whole, as
   * Bybit's order topic does, when it is placed, when it fills and when it is cancelled. For
   * [accountFeed].
   */
  fun pushingFeed(): Flow<NativeFeedSignal<BybitV5AccountSubMessage>> = flow {
    val pushes = Channel<NativeFeedSignal<BybitV5AccountSubMessage>>(Channel.UNLIMITED)
    feeds += pushes
    try {
      emit(NativeFeedSignal.Live)
      for (push in pushes) emit(push)
    } finally {
      feeds -= pushes
    }
  }

  private fun push(order: BybitV5Order, rejectReason: String = "EC_NoError") {
    val pushed =
        BybitOrderInternal(
            category = order.category,
            marketUnit = order.marketUnit,
            orderLinkId = order.orderLinkId,
            createdTime = order.createdTime,
            orderStatus = order.orderStatus,
            orderId = order.orderId,
            symbol = order.symbol,
            qty = order.qty,
            side = order.side,
            price = order.price,
            avgPrice = order.avgPrice,
            leavesQty = order.leavesQty,
            leavesValue = order.leavesValue,
            cumExecQty = order.cumExecQty,
            cumExecValue = order.cumExecValue,
            cumExecFee = order.cumExecFee,
            cumFeeDetail = order.cumFeeDetail,
            orderType = order.orderType,
            triggerPrice = order.triggerPrice,
            triggerDirection = order.triggerDirection,
            triggerBy = order.triggerBy,
            rejectReason = rejectReason,
            createType = order.createType,
            reduceOnly = order.reduceOnly,
            timeInForce = order.timeInForce,
            positionIdx = order.positionIdx,
        )
    val message = BybitV5AccountSubMessage(BybitV5Topic.ORDER, listOf(pushed))
    feeds.forEach { it.trySend(NativeFeedSignal.Message(message)) }
  }

  private fun called(call: String, credentials: Credential.ApiKey, request: Any? = null) {
    calls += call
    if (accountKey != null && credentials.key != accountKey)
        throw bybitRetCodeError(10003, "API key is invalid.")!!
    before(call, request)
  }

  override suspend fun getInstruments(category: BybitProductType): List<BybitInstrument> {
    calls += "getInstruments"
    return instruments[category].orEmpty()
  }

  override suspend fun symbolsToInstruments(category: BybitProductType): Map<String, Instrument> {
    calls += "symbolsToInstruments"
    return symbols[category].orEmpty()
  }

  override suspend fun refreshSymbolsToInstruments(
      category: BybitProductType
  ): Map<String, Instrument> {
    calls += "refreshSymbolsToInstruments"
    refreshes += category
    return (refreshedSymbols ?: symbols)[category].orEmpty()
  }

  override suspend fun delistedInstrument(category: BybitProductType, symbol: String): Instrument? {
    calls += "delistedInstrument"
    return delisted[category to symbol]
  }

  override suspend fun getAccountInfo(credentials: Credential.ApiKey): BybitV5AccountInfo {
    called("getAccountInfo", credentials)
    return accountInfo()
  }

  override suspend fun getWalletBalances(
      credentials: Credential.ApiKey,
      accountType: BybitV5AccountType,
  ): List<BybitV5WalletBalance> {
    called("getWalletBalances", credentials)
    check(accountType == BybitV5AccountType.UNIFIED) { "Only the unified account is read" }
    return account?.let { listOf(it.wallet(working())) } ?: walletBalances()
  }

  override suspend fun getPositions(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      limit: Int,
  ): List<BybitV5Position> {
    called("getPositions", credentials)
    return account?.positions(category, symbol, settleCoin, working())
        ?: positions(category, symbol, settleCoin)
  }

  /**
   * An order rests when it is a limit order or waits on a trigger; a market order fills. On an
   * [account], an order fills when the book trades it: a market order, and a limit order priced at
   * or through the other side. One that is to fill at once or be cancelled, and does not trade, is
   * cancelled, as is a post only order that would trade.
   */
  override suspend fun placeOrder(
      credentials: Credential.ApiKey,
      order: BybitV5NewOrder,
  ): BybitV5OrderResponse {
    placed += order
    called("placeOrder", credentials, order)
    // As Bybit answers a second open order with one orderLinkId, on spot and on a contract.
    val spot = order.category == BybitProductType.spot
    if (!order.orderLinkId.isNullOrEmpty() &&
        orders.any {
          it.isOpen() &&
              it.orderLinkId == order.orderLinkId &&
              (it.category == BybitProductType.spot) == spot
        })
        throw (if (spot) bybitRetCodeError(170141, "Duplicate clientOrderId.")
        else bybitRetCodeError(110072, "OrderLinkedID is duplicate"))!!
    val account = account
    account?.refusal(order, working())?.let { throw it }
    val tradesAt = account?.book?.let { order.tradesAt(it) }
    val atOnce =
        order.timeInForce == BybitV5TimeInForce.IOC || order.timeInForce == BybitV5TimeInForce.FOK
    val postOnly = order.timeInForce == BybitV5TimeInForce.PostOnly
    val held =
        BybitV5Order(
            category = order.category,
            marketUnit = order.marketUnit?.name,
            orderLinkId = order.orderLinkId.orEmpty(),
            createdTime = now().toString(),
            orderStatus =
                when {
                  order.triggerPrice != null -> BybitV5OrderStatus.Untriggered
                  account == null && order.orderType == BybitV5OrderType.Market ->
                      BybitV5OrderStatus.Filled
                  account != null && (if (tradesAt != null) postOnly else atOnce) ->
                      BybitV5OrderStatus.Cancelled
                  else -> BybitV5OrderStatus.New
                },
            orderId = "${orders.size + 1}",
            symbol = order.symbol,
            qty = order.qty,
            side = order.side,
            price = order.price,
            leavesQty = order.qty.takeIf { account != null },
            cumExecQty = BigDecimal.ZERO,
            cumExecValue = BigDecimal.ZERO.takeIf { account != null },
            cumExecFee = BigDecimal.ZERO.takeIf { account != null },
            orderType = order.orderType,
            triggerPrice = order.triggerPrice,
            // As Bybit does: an order placed with no direction, as every spot order is, reads 0.
            triggerDirection = order.triggerDirection ?: 0,
            triggerBy = order.triggerBy,
            createType = "CreateByUser".takeIf { order.category != BybitProductType.spot },
            reduceOnly = order.reduce_only ?: false,
            timeInForce = order.timeInForce?.name,
            positionIdx = order.positionIdx ?: 0,
        )
    if (account == null || tradesAt == null || held.orderStatus != BybitV5OrderStatus.New) {
      orders += held
      push(held, if (tradesAt != null && postOnly) "EC_PostOnlyWillTakeLiquidity" else "EC_NoError")
    } else {
      val fill = account.fill(held, tradesAt, now(), "fill-${held.orderId}")
      orders += fill.order
      executions =
          executions + (order.category to executions[order.category].orEmpty() + fill.execution)
      transactionLog = transactionLog + fill.rows
      push(fill.order)
    }
    return BybitV5OrderResponse(held.orderId, held.orderLinkId)
  }

  private val readBefore = mutableSetOf<String>()

  /**
   * Fires the order if its trigger is at the touch, from the second read of it on, as if a trade
   * had come there. Its limit, where it has one, is taken to be through the touch.
   */
  private fun fireAtTouch(orderId: String) {
    val account = account ?: return
    val at = orders.indexOfFirst { it.orderId == orderId }
    val order = orders.getOrNull(at) ?: return
    val trigger = order.triggerPrice ?: return
    val book = account.book
    if (order.orderStatus != BybitV5OrderStatus.Untriggered || trigger !in book.bid..book.ask)
        return
    if (readBefore.add(orderId)) return
    val price = if (order.side == BybitSideV5.Buy) book.ask else book.bid
    val fill =
        account.fill(
            order.copy(orderStatus = BybitV5OrderStatus.New), price, now(), "fill-$orderId")
    orders[at] = fill.order
    executions =
        executions + (order.category!! to executions[order.category].orEmpty() + fill.execution)
    transactionLog = transactionLog + fill.rows
    push(fill.order)
  }

  /** The price [book] trades the order at now, or null when it does not trade it. */
  private fun BybitV5NewOrder.tradesAt(book: FakeBook): BigDecimal? =
      when {
        triggerPrice != null -> null
        orderType == BybitV5OrderType.Market -> if (side == BybitSideV5.Buy) book.ask else book.bid
        side == BybitSideV5.Buy -> book.ask.takeIf { price!! >= it }
        else -> book.bid.takeIf { price!! <= it }
      }

  /** As Bybit answers a cancel of an order it does not hold, and of one it holds closed. */
  private fun noSuchOrder(category: BybitProductType): ExecutionHostException =
      if (category == BybitProductType.spot) bybitRetCodeError(170213, "Order does not exist.")!!
      else bybitRetCodeError(110001, "order not exists or too late to cancel")!!

  /**
   * Cancels the open order named. On spot Bybit looks only among the orders its filter names, which
   * with no filter are those that work: an order that waits on a trigger is found among the stop
   * orders alone.
   */
  private fun cancelHeld(
      category: BybitProductType,
      symbol: String,
      orderId: String?,
      orderLinkId: String?,
      orderFilter: BybitV5OrderFilter? = null,
  ): ExecutionHostException? {
    val at =
        orders.indexOfFirst {
          it.category == category &&
              it.symbol == symbol &&
              (if (orderId != null) it.orderId == orderId else it.orderLinkId == orderLinkId) &&
              it.isOpen() &&
              (category != BybitProductType.spot ||
                  orderFilter != BybitV5OrderFilter.tpslOrder &&
                      (it.triggerPrice != null) == (orderFilter == BybitV5OrderFilter.StopOrder))
        }
    if (at < 0) return noSuchOrder(category)
    orders[at] = orders[at].copy(orderStatus = BybitV5OrderStatus.Cancelled)
    push(orders[at])
    return null
  }

  override suspend fun cancelOrder(credentials: Credential.ApiKey, cancel: BybitV5CancelOrder) {
    cancels += cancel
    called("cancelOrder", credentials, cancel)
    cancelHeld(
            cancel.category, cancel.symbol, cancel.orderId, cancel.orderLinkId, cancel.orderFilter)
        ?.let { throw it }
  }

  override suspend fun cancelBatchOrders(
      credentials: Credential.ApiKey,
      request: BybitV5BatchCancelOrderRequest,
  ): BybitV5BatchCancelResult {
    batchCancels += request
    called("cancelBatchOrders", credentials, request)
    val refusals =
        request.request.map { cancelHeld(request.category, it.symbol, it.orderId, it.orderLinkId) }
    return BybitV5BatchCancelResult(
        list =
            request.request.map {
              BybitV5BatchCancelResultItem(request.category, it.symbol, it.orderId, it.orderLinkId)
            },
        extInfo =
            refusals.map { refusal ->
              BybitV5BatchRetExtInfoItem(
                  code = refusal?.error?.nativeCode?.toInt() ?: 0,
                  msg = refusal?.error?.nativeDescription ?: "OK")
            })
  }

  override suspend fun cancelAllOrders(
      credentials: Credential.ApiKey,
      cancelAll: BybitV5CancelAllOrders,
  ) {
    cancelAlls += cancelAll
    called("cancelAllOrders", credentials, cancelAll)
    val stops = cancelAll.orderFilter == BybitV5OrderFilter.StopOrder
    orders.replaceAll {
      val inScope =
          it.category == cancelAll.category &&
              (cancelAll.symbol == null || it.symbol == cancelAll.symbol) &&
              (cancelAll.settleCoin == null || it.settlesIn(cancelAll.settleCoin)) &&
              (cancelAll.category != BybitProductType.spot ||
                  cancelAll.orderFilter != BybitV5OrderFilter.tpslOrder &&
                      (it.triggerPrice != null) == stops)
      if (inScope && it.isOpen()) it.copy(orderStatus = BybitV5OrderStatus.Cancelled).also(::push)
      else it
    }
  }

  /**
   * The orders [category] is asked for. A lookup by the caller's ID in either category of
   * derivatives is answered with the orders of both, whatever symbol is asked for, as Bybit does.
   */
  private fun held(
      category: BybitProductType,
      symbol: String?,
      orderId: String?,
      orderLinkId: String?,
  ): List<BybitV5Order> =
      if (orderLinkId != null && category != BybitProductType.spot)
          orders.filter { it.category != BybitProductType.spot && it.orderLinkId == orderLinkId }
      else
          orders.filter {
            it.category == category &&
                (symbol == null || it.symbol == symbol) &&
                (orderId == null || it.orderId == orderId) &&
                (orderLinkId == null || it.orderLinkId == orderLinkId)
          }

  /** The working orders only: one that has closed is in the history. */
  override suspend fun getOrders(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      orderId: String?,
      orderLinkId: String?,
      orderFilter: BybitV5OrderFilter?,
      limit: Int,
  ): List<BybitV5Order> {
    called("getOrders", credentials, category)
    orderId?.let { fireAtTouch(it) }
    return held(category, symbol, orderId, orderLinkId).filter { it.isOpen() }.take(limit)
  }

  override suspend fun getOrdersPage(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      cursor: String?,
      limit: Int,
  ): BybitListResult<BybitV5Order> {
    called("getOrdersPage", credentials, category)
    val open =
        held(category, symbol, null, null)
            .filter {
              (it.isOpen() || it.orderId in listedOnceClosed) &&
                  (settleCoin == null || it.settlesIn(settleCoin))
            }
            .sortedByDescending { it.createdTime.toLong() }
    val from = cursor?.toInt() ?: 0
    val size = minOf(limit, openOrderPageSize)
    val page = open.drop(from).take(size)
    // Bybit gives a cursor with every page that has an order, and a blank one with a page of none.
    return BybitListResult(page, if (page.isEmpty()) "" else "${from + page.size}")
  }

  /** Every order held, working or not, newest created first, within the times asked for. */
  override suspend fun getOrdersHistory(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      orderId: String?,
      orderLinkId: String?,
      orderFilter: BybitV5OrderFilter?,
      orderStatuses: List<BybitV5OrderStatus>,
      limit: Int,
      cursor: String?,
      startTime: Long?,
      endTime: Long?,
  ): BybitCategoryListResult<BybitV5Order> {
    called("getOrdersHistory", credentials, category)
    if (startTime != null || endTime != null) historyWindows += Triple(category, startTime, endTime)
    if (orderStatuses.isNotEmpty() &&
        startTime != null &&
        startTime < now() - 7.days.inWholeMilliseconds)
        throw bybitRetCodeError(10001, "Parameter orderStatus input is invalid.")!!
    val history =
        held(category, symbol, orderId, orderLinkId)
            .filter { orderId != null || orderLinkId != null || it.isListed(orderStatuses) }
            .filter {
              val created = it.createdTime.toLong()
              (startTime == null || created >= startTime) && (endTime == null || created <= endTime)
            }
            .sortedByDescending { it.createdTime.toLong() }
            .take(limit)
    return BybitCategoryListResult(category, history)
  }

  /** An order closed with nothing traded is listed only by its status, and for a day. */
  private fun BybitV5Order.isListed(statuses: List<BybitV5OrderStatus>): Boolean {
    val untraded = orderStatus in UNTRADED && (cumExecQty?.signum() ?: 0) == 0
    return if (statuses.isEmpty()) !untraded
    else
        untraded &&
            orderStatus in statuses &&
            (updatedTime ?: createdTime).toLong() >= now() - 1.days.inWholeMilliseconds
  }

  /** Newest first, a page at a time by a cursor that counts what came before. */
  override suspend fun getExecutions(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      orderId: String?,
      orderLinkId: String?,
      baseCoin: String?,
      settleCoin: String?,
      startTime: Long?,
      endTime: Long?,
      execType: String?,
      limit: Int,
      cursor: String?,
  ): BybitCategoryListResult<BybitV5Execution> {
    called("getExecutions", credentials, category)
    check(execType == "Trade") { "Only trades are fills" }
    if (startTime != null || endTime != null) historyWindows += Triple(category, startTime, endTime)
    val from = cursor?.toInt() ?: 0
    val page =
        executions[category]
            .orEmpty()
            .filter {
              val at = it.execTime.toLong()
              (symbol == null || it.symbol == symbol) &&
                  (orderId == null || it.orderId == orderId) &&
                  (startTime == null || at >= startTime) &&
                  (endTime == null || at <= endTime)
            }
            .sortedByDescending { it.execTime.toLong() }
            .drop(from)
            .take(limit)
    return BybitCategoryListResult(
        category, page, "${from + page.size}".takeIf { page.isNotEmpty() })
  }

  private fun unused(call: String): Nothing = error("$call is not faked")

  override suspend fun setPositionMode(credentials: Credential.ApiKey, set: PositionModeSet) {
    positionModeSets += set
    called("setPositionMode", credentials, set)
    account?.setPositionMode(set, working())
  }

  override suspend fun setLeverage(credentials: Credential.ApiKey, set: BybitLeverageSet) {
    leverageSets += set
    called("setLeverage", credentials, set)
    account?.setLeverage(set)
  }

  /**
   * As the live endpoint serves its log: newest first, both ends of a window inclusive, at most 7
   * days a request, and a cursor on every page that has a row, the last one included.
   */
  override suspend fun getTransactionLog(
      credentials: Credential.ApiKey,
      category: BybitProductType?,
      currency: String?,
      baseCoin: String?,
      type: String?,
      startTime: Long?,
      endTime: Long?,
      limit: Int,
      cursor: String?,
  ): BybitListResult<BybitV5TransactionLogEntry> {
    called("getTransactionLog", credentials, cursor)
    val start = checkNotNull(startTime) { "The log is asked for by window" }
    val end = checkNotNull(endTime) { "The log is asked for by window" }
    check(end - start <= 7.days.inWholeMilliseconds) { "A window of more than 7 days" }
    val from = cursor?.toInt() ?: 0
    val page =
        transactionLog
            .filter { it.transactionTime.toLong() in start..end }
            .sortedByDescending { it.transactionTime.toLong() }
            .drop(from)
            .take(minOf(limit, transactionLogPageSize))
    return BybitListResult(page, "${from + page.size}".takeIf { page.isNotEmpty() })
  }

  override fun subscribeToAccount(
      credentials: Credential.ApiKey
  ): Flow<NativeFeedSignal<BybitV5AccountSubMessage>> = flow {
    called("subscribeToAccount", credentials)
    emitAll(accountFeed())
  }

  override suspend fun getApiKeyInformation(credentials: Credential.ApiKey) =
      unused("getApiKeyInformation")

  override suspend fun getCoinsBalance(
      credentials: Credential.ApiKey,
      accountType: BybitV5AccountType,
      coins: List<String>?,
  ) = unused("getCoinsBalance")

  override suspend fun getLoanAccount(credentials: Credential.ApiKey, tokenId: String?) =
      unused("getLoanAccount")

  override suspend fun getCurrencyCollateralInfo(
      credentials: Credential.ApiKey,
      currency: String?
  ) = unused("getCurrencyCollateralInfo")
}

private val UNTRADED =
    listOf(
        BybitV5OrderStatus.Cancelled, BybitV5OrderStatus.Rejected, BybitV5OrderStatus.Deactivated)

private val OPEN =
    setOf(
        BybitV5OrderStatus.Created,
        BybitV5OrderStatus.New,
        BybitV5OrderStatus.PartiallyFilled,
        BybitV5OrderStatus.Untriggered,
    )

private fun BybitV5Order.isOpen() = orderStatus in OPEN

/** A linear contract settles in USDC when its symbol says so, and in USDT otherwise. */
private fun BybitV5Order.settlesIn(coin: String): Boolean =
    category != BybitProductType.linear ||
        (if (symbol.endsWith("PERP") || symbol.endsWith("USDC")) "USDC" else "USDT") == coin

/** Answers with each of [answers] in turn, and with the last of them from then on. */
fun <T> inTurn(vararg answers: T): () -> T {
  var next = 0
  return { answers[minOf(next++, answers.lastIndex)] }
}

private val bybitJson =
    kotlinx.serialization.json.Json {
      coerceInputValues = true
      ignoreUnknownKeys = true
      explicitNulls = false
    }

fun accountInfoFixture(mode: String): BybitV5AccountInfo =
    bybitJson.decodeFromString(
        """{"marginMode":"$mode","updatedTime":"1706778702000","unifiedMarginStatus":5,"dcpStatus":"OFF","timeWindow":0,"smpGroup":0,"isMasterTrader":false,"spotHedgingStatus":"OFF"}""")

/** A unified wallet as Bybit sent one, with only what a test varies replaced. A blank is "". */
fun unifiedWalletFixture(
    totalEquity: String = "70.04614686",
    totalMarginBalance: String = "69.86496983",
    totalAvailableBalance: String = "69.86496983",
    totalInitialMargin: String = "0",
    totalMaintenanceMargin: String = "0",
    accountMMRate: String = "0",
    coins: List<String> =
        listOf(
            walletCoinJson("BTC", walletBalance = "0.00011992"),
            walletCoinJson("USDT", walletBalance = "61.08001472")),
): BybitV5WalletBalance =
    bybitJson.decodeFromString(
        """{"accountIMRate":"0","accountMMRate":"$accountMMRate","accountIMRateByMp":"0","accountMMRateByMp":"0","accountLTV":"0","accountType":"UNIFIED",
          "totalEquity":"$totalEquity","totalWalletBalance":"69.86496983","totalMarginBalance":"$totalMarginBalance","totalAvailableBalance":"$totalAvailableBalance",
          "totalPerpUPL":"0","totalInitialMargin":"$totalInitialMargin","totalMaintenanceMargin":"$totalMaintenanceMargin","totalInitialMarginByMp":"0","totalMaintenanceMarginByMp":"0",
          "coin":[${coins.joinToString(",")}]}""")

fun walletCoinJson(
    coin: String,
    walletBalance: String,
    totalPositionIM: String = "0",
    totalOrderIM: String = "0",
    locked: String = "0",
    bonus: String = "0",
) =
    """{"coin":"$coin","equity":"$walletBalance","usdValue":"60.98729526","walletBalance":"$walletBalance","unrealisedPnl":"0","totalPositionIM":"$totalPositionIM","totalPositionMM":"0","totalOrderIM":"$totalOrderIM","locked":"$locked","bonus":"$bonus","collateralSwitch":true,"marginCollateral":true,"borrowAmount":"0","availableToBorrow":"","availableToWithdraw":"","accruedInterest":"0","cumRealisedPnl":"0"}"""
