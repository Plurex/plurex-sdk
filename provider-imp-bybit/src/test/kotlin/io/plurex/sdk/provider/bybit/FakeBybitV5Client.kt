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
 * A fake of Bybit's client. A test sets the answers to the market and portfolio reads. The fake
 * keeps orders like a small Bybit: an order can be placed, found, listed and cancelled. It uses
 * Bybit's own error codes to refuse an unknown order, a closed order, and a second open order with
 * the same orderLinkId. It keeps the settings that it is given, and serves a transaction log in
 * windows as Bybit does. A test supplies the feed of the private stream. [pushingFeed] is a feed
 * that pushes each order when it is placed and when it is cancelled. The fake records the calls it
 * receives, and supports nothing else.
 *
 * With an [account], the fake also trades. The wallet, the positions and the settings are then
 * those of the account, and an order that the account cannot fund is refused. A market order, or a
 * limit order priced through the account's book, fills at once. The fill adds an execution and
 * transaction log rows, and pushes the filled order.
 */
class FakeBybitV5Client : BybitV5ClientApi {
  var instruments: Map<BybitProductType, List<BybitInstrument>> = emptyMap()

  /** The cached symbols of each category, and the symbols that a reload returns. */
  var symbols: Map<BybitProductType, Map<String, Instrument>> = emptyMap()
  var refreshedSymbols: Map<BybitProductType, Map<String, Instrument>>? = null

  /** The markets that are no longer listed but that Bybit still describes. */
  var delisted: Map<Pair<BybitProductType, String>, Instrument> = emptyMap()

  var accountInfo: () -> BybitV5AccountInfo = { error("No account info was set") }
  var walletBalances: () -> List<BybitV5WalletBalance> = { emptyList() }
  var positions:
      (category: BybitProductType, symbol: String?, settleCoin: String?) -> List<BybitV5Position> =
      { _, _, _ ->
        emptyList()
      }

  /**
   * The account that orders trade on. If it is null, nothing trades: the test sets the wallet and
   * the positions, and a market order is stored as filled with nothing traded.
   */
  var account: FakeBybitAccount? = null

  /** Gives the fake an account that holds [coins] and trades at [book]. */
  fun trading(book: FakeBook, coins: Map<String, String>): FakeBybitAccount =
      FakeBybitAccount(book, coins) { category, symbol ->
            instruments[category].orEmpty().first { it.symbol == symbol }
          }
          .also { account = it }

  /** The API key of the only account. Any other key is rejected. If null, every key is accepted. */
  var accountKey: String? = null

  /** The stored orders, each with its category. A test can add orders here. */
  val orders = mutableListOf<BybitV5Order>()

  /** The IDs of closed orders that Bybit still lists among its working orders. */
  val listedOnceClosed = mutableSetOf<String>()

  /** The stored executions, by category. */
  var executions: Map<BybitProductType, List<BybitV5Execution>> = emptyMap()

  /** The largest number of open orders on a page. */
  var openOrderPageSize = 50

  /** The creation time of an order placed here. */
  var now: () -> Long = System::currentTimeMillis

  /**
   * Called with the name and request of each order call before it is answered. It can throw to fail
   * the call.
   */
  var before: (call: String, request: Any?) -> Unit = { _, _ -> }

  /** The name of every call made. */
  val calls = mutableListOf<String>()
  val refreshes = mutableListOf<BybitProductType>()

  /** The request of each order command, including those that were refused. */
  val placed = mutableListOf<BybitV5NewOrder>()
  val cancels = mutableListOf<BybitV5CancelOrder>()
  val batchCancels = mutableListOf<BybitV5BatchCancelOrderRequest>()
  val cancelAlls = mutableListOf<BybitV5CancelAllOrders>()

  /** The time windows of the history requests, as category, start and end. */
  val historyWindows = mutableListOf<Triple<BybitProductType, Long?, Long?>>()

  /** The settings requested, including those that were refused. */
  val leverageSets = mutableListOf<BybitLeverageSet>()
  val positionModeSets = mutableListOf<PositionModeSet>()

  /** The rows of the transaction log, in any order, and the largest number of them on a page. */
  var transactionLog: List<BybitV5TransactionLogEntry> = emptyList()
  var transactionLogPageSize = 50

  /** The feed that an account's private stream delivers when it is collected. */
  var accountFeed: () -> Flow<NativeFeedSignal<BybitV5AccountSubMessage>> = {
    error("No account feed was set")
  }

  /** The stored orders that are still working. */
  fun working(): List<BybitV5Order> = orders.filter { it.isOpen() }

  private val feeds = mutableListOf<Channel<NativeFeedSignal<BybitV5AccountSubMessage>>>()

  /**
   * A private stream that is live as soon as it is collected. It pushes the whole order, as Bybit's
   * order topic does, when an order is placed, filled or cancelled. Use it as [accountFeed].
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
   * Without an [account], a limit order or an order with a trigger rests, and a market order fills.
   * With an [account], a market order fills, and so does a limit order that reaches the other side
   * of the book. An order that must fill immediately or be cancelled is cancelled if it does not
   * trade. A post only order is cancelled if it would trade.
   */
  override suspend fun placeOrder(
      credentials: Credential.ApiKey,
      order: BybitV5NewOrder,
  ): BybitV5OrderResponse {
    placed += order
    called("placeOrder", credentials, order)
    // Bybit refuses a second open order with the same orderLinkId, on spot and on contracts.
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
            // As on Bybit, an order placed without a direction reads back as 0. That includes every
            // spot order.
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
   * Fires the order's trigger if the trigger price is within the best bid and ask, as if a trade
   * had happened there. This happens from the second read of the order on. A limit price is not
   * checked: the order always fills.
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

  /** The price at which [book] trades the order now, or null if it does not trade. */
  private fun BybitV5NewOrder.tradesAt(book: FakeBook): BigDecimal? =
      when {
        triggerPrice != null -> null
        orderType == BybitV5OrderType.Market -> if (side == BybitSideV5.Buy) book.ask else book.bid
        side == BybitSideV5.Buy -> book.ask.takeIf { price!! >= it }
        else -> book.bid.takeIf { price!! <= it }
      }

  /** Bybit's answer to a cancel of an order that is unknown or already closed. */
  private fun noSuchOrder(category: BybitProductType): ExecutionHostException =
      if (category == BybitProductType.spot) bybitRetCodeError(170213, "Order does not exist.")!!
      else bybitRetCodeError(110001, "order not exists or too late to cancel")!!

  /**
   * Cancels the named open order. On spot, Bybit looks only among the orders that its filter names.
   * With no filter those are the ordinary working orders. An order that waits on a trigger is found
   * only with the stop order filter.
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
   * The stored orders that match a query. As on Bybit, a lookup by orderLinkId in either
   * derivatives category returns orders of both, and ignores the symbol.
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

  /** Only the working orders. A closed order is in the history. */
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
    // Bybit sends a cursor with every page that has an order, and a blank one with an empty page.
    return BybitListResult(page, if (page.isEmpty()) "" else "${from + page.size}")
  }

  /**
   * Every stored order, working or not, newest first by creation time, within the requested times.
   */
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

  /** An order that closed with nothing traded is listed only by status, and only for one day. */
  private fun BybitV5Order.isListed(statuses: List<BybitV5OrderStatus>): Boolean {
    val untraded = orderStatus in UNTRADED && (cumExecQty?.signum() ?: 0) == 0
    return if (statuses.isEmpty()) !untraded
    else
        untraded &&
            orderStatus in statuses &&
            (updatedTime ?: createdTime).toLong() >= now() - 1.days.inWholeMilliseconds
  }

  /** Newest first, one page at a time. The cursor counts the executions already returned. */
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
   * Serves the log like the real endpoint: newest first, with both ends of a window inclusive and
   * at most 7 days in one request. Every page that has a row also has a cursor, including the last
   * one.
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

/** A linear contract settles in USDC if its symbol says so, and otherwise in USDT. */
private fun BybitV5Order.settlesIn(coin: String): Boolean =
    category != BybitProductType.linear ||
        (if (symbol.endsWith("PERP") || symbol.endsWith("USDC")) "USDC" else "USDT") == coin

/** Returns each of [answers] in turn, and then repeats the last one. */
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

/** A real unified wallet from Bybit, where a test can replace some values. A blank value is "". */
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
