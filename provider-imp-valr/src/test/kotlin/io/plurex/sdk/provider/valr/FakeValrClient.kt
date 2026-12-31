package io.plurex.sdk.provider.valr

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.valr.client.*
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** An order as the fake stores it. Each of VALR's order formats is built from it. */
data class FakeValrOrder(
    val id: String,
    val pair: String,
    val side: ValrMarketSide,
    val type: String,
    val price: BigDecimal,
    val quantity: BigDecimal,
    val remaining: BigDecimal = quantity,
    val status: String = ValrStatusTypes.PLACED,
    val stopPrice: BigDecimal? = null,
    val customerOrderId: String? = null,
    val createdAt: Instant = Instant.parse("2026-10-27T23:59:00Z"),
    val updatedAt: Instant? = null,
    val failedReason: String? = null,
    val averagePrice: BigDecimal = BigDecimal.ZERO,
    val totalFee: BigDecimal = BigDecimal.ZERO,
    val feeCurrency: String = "USDT",
) {
  fun isOpen() = status in OPEN

  fun toStatus() =
      ValrStatusOrder(
          orderId = id,
          customerOrderId = customerOrderId,
          orderStatusType = status,
          currencyPair = pair,
          originalPrice = price,
          remainingQuantity = remaining,
          originalQuantity = quantity,
          orderSide = side.name.lowercase(),
          orderType = type,
          failedReason = failedReason.orEmpty(),
          orderCreatedAt = createdAt.toString(),
          orderUpdatedAt = updatedAt?.toString(),
          stopPrice = stopPrice)

  fun toOpen() =
      ValrOpenOrder(
          orderId = id,
          customerOrderId = customerOrderId,
          side = side.name.lowercase(),
          type = type,
          price = price,
          stopPrice = stopPrice,
          currencyPair = pair,
          createdAt = createdAt.toString(),
          updatedAt = updatedAt?.toString(),
          status = status,
          originalQuantity = quantity,
          remainingQuantity = remaining)

  fun toHistory() =
      ValrHistoryOrder(
          orderId = id,
          customerOrderId = customerOrderId,
          orderStatusType = status,
          currencyPair = pair,
          averagePrice = averagePrice,
          originalPrice = price,
          remainingQuantity = remaining,
          originalQuantity = quantity,
          total = averagePrice * (quantity - remaining),
          totalFee = totalFee,
          feeCurrency = feeCurrency,
          orderSide = side.name.lowercase(),
          orderType = type,
          failedReason = failedReason.orEmpty(),
          orderCreatedAt = createdAt.toString(),
          orderUpdatedAt = updatedAt?.toString(),
          stopPrice = stopPrice)

  private companion object {
    val OPEN =
        setOf(ValrStatusTypes.PLACED, ValrStatusTypes.ACTIVE, ValrStatusTypes.PARTIALLY_FILLED)
  }
}

/** The parameters of an order history request. */
data class FakeValrHistoryRequest(
    val market: Instrument?,
    val skip: Int,
    val limit: Int,
    val startTime: Instant?,
    val endTime: Instant?,
    val statuses: List<String>?,
    val excludeFailures: Boolean? = null,
    val showZeroVolumeCancels: Boolean? = null,
)

/** The parameters of a trade history request. */
data class FakeValrTradesRequest(
    val market: Instrument?,
    val skip: Int,
    val limit: Int,
    val startTime: Instant?,
    val endTime: Instant?,
)

/**
 * A fake of VALR's client. A test sets the answers to the market, portfolio, transaction and
 * settings reads. The fake keeps orders like a small VALR: an order can be placed, read, listed and
 * cancelled. Like VALR, it accepts an order before deciding on it, so an order that fails is
 * accepted first and then reads as failed. It also accepts a cancel of any order, even if there is
 * nothing to cancel. It records the calls it receives.
 *
 * Without an [exchange], only a market order trades, at [fillPrice], and no balance is checked. A
 * [FakeValrExchange] adds an account. Orders then change its balances and positions, and write
 * trades and records. Its leverage can be set, and an account stream pushes the changes.
 */
class FakeValrClient : ValrClientApi {
  var pairs: List<ValrCurrencyPair> = emptyList()

  /** The order types of each pair. If null, every pair takes market and limit orders. */
  var marketOrderTypes: List<ValrMarketOrderTypes>? = null
  var summaries: List<ValrMarketSummary> = emptyList()

  /**
   * The cached symbols, which by default are those of [pairs], and the symbols that a reload
   * returns.
   */
  var symbols: Map<String, Instrument>? = null
  var refreshedSymbols: Map<String, Instrument>? = null

  var balances: () -> List<ValrAccount> = { emptyList() }
  var marginStatus: () -> ValrAccountMarginStatus = {
    ValrAccountMarginStatus(marginEnabled = true, futuresEnabled = true)
  }
  var marginInformation: () -> ValrAccountMarginInformation = { marginInformationFixture() }
  var leverage: (Instrument) -> ValrAccountLeverageInformation = {
    ValrAccountLeverageInformation(leverageMultiple = null)
  }
  var positions: () -> List<ValrPosition> = { emptyList() }

  /** The account's trades and its transaction records, newest first. */
  var trades: List<ValrAccountTrade> = emptyList()
  var transactions: List<ValrTransactionRecord> = emptyList()

  /** The feed that the account stream delivers when it is collected. */
  var accountFeed: () -> Flow<NativeFeedSignal<ValrAccountSubMessage>> = {
    error("No account feed was set")
  }

  /** The API key of the only account. Any other key is rejected. If null, every key is accepted. */
  var accountKey: String? = null

  /** The stored orders. A test can add orders here. */
  val orders = mutableListOf<FakeValrOrder>()

  /** The account that the orders trade on. A [FakeValrExchange] sets this when it is created. */
  var exchange: FakeValrExchange? = null

  /** The ID of the next order placed. */
  fun nextOrderId(): String = "${orders.size + 1}"

  /** The creation time of an order placed here. */
  var now: () -> Instant = { Clock.System.now() }

  /** The reason why VALR fails an order after accepting it, or null to place the order. */
  var failing: (request: Any) -> String? = { null }

  /** How much of an order has traded before [failing] fails it. */
  var tradedBeforeFailing: BigDecimal = BigDecimal.ZERO

  /** The price a market order fills at. */
  var fillPrice: BigDecimal = BigDecimal("60000")

  /**
   * Called with the name and request of each account call before it is answered. It can throw to
   * fail the call.
   */
  var before: (call: String, request: Any?) -> Unit = { _, _ -> }

  /** The name of every call made. */
  val calls = mutableListOf<String>()

  /** The request of each command, including those that were refused. */
  val limits = mutableListOf<ValrLimitOrderNew>()
  val stops = mutableListOf<ValrStopLimitOrderNew>()
  val markets = mutableListOf<ValrMarketOrderNew>()
  val cancels = mutableListOf<ValrOrderRequest>()
  val leverageSets = mutableListOf<Pair<Instrument, ValrSetLeverageRequest>>()

  val historyRequests = mutableListOf<FakeValrHistoryRequest>()
  val tradesRequests = mutableListOf<FakeValrTradesRequest>()
  val transactionStarts = mutableListOf<Pair<Instant?, Int>>()

  /** The stored orders that are still working. */
  fun working(): List<FakeValrOrder> = orders.filter { it.isOpen() }

  private fun called(call: String, credential: Credential.ApiKey, request: Any? = null) {
    calls += call
    if (accountKey != null && credential.key != accountKey)
        throw valrStatusError(401, """{"code":-93,"message":"Unauthorized"}""")
    before(call, request)
  }

  private fun noSuchOrder(): ExecutionHostException =
      valrStatusError(404, "", notFound = ErrorCodes.ORDER_NOT_FOUND)

  override suspend fun currencyPairs(): List<ValrCurrencyPair> {
    calls += "currencyPairs"
    return pairs
  }

  override suspend fun marketSummary(): List<ValrMarketSummary> {
    calls += "marketSummary"
    return summaries
  }

  override suspend fun marketSummary(pair: Instrument): ValrMarketSummary {
    calls += "marketSummary"
    return summaries.firstOrNull { it.currencyPair == pair.toValrSymbol() }
        ?: ValrMarketSummary(currencyPair = pair.toValrSymbol())
  }

  override suspend fun orderTypes(): List<ValrMarketOrderTypes> {
    calls += "orderTypes"
    return marketOrderTypes
        ?: pairs.map { ValrMarketOrderTypes(it.symbol, listOf("MARKET", "LIMIT")) }
  }

  private fun listed(): Map<String, Instrument> =
      pairs.mapNotNull { pair -> pair.toInstrument()?.let { pair.symbol to it } }.toMap()

  override suspend fun symbolsToInstruments(): Map<String, Instrument> {
    calls += "symbolsToInstruments"
    return symbols ?: listed()
  }

  override suspend fun refreshSymbolsToInstruments(): Map<String, Instrument> {
    calls += "refreshSymbolsToInstruments"
    return refreshedSymbols ?: symbols ?: listed()
  }

  private fun place(
      request: Any,
      pair: String,
      side: ValrMarketSide,
      type: String,
      price: BigDecimal,
      quantity: BigDecimal,
      customerOrderId: String?,
      stopPrice: BigDecimal? = null,
      filled: Boolean = false,
  ): ValrOrderCreatedResponse {
    val reason = failing(request)
    val held =
        FakeValrOrder(
            id = nextOrderId(),
            pair = pair,
            side = side,
            type = type,
            price = price,
            quantity = quantity,
            remaining =
                when {
                  reason != null -> quantity - tradedBeforeFailing
                  filled -> BigDecimal.ZERO
                  else -> quantity
                },
            status =
                when {
                  reason != null -> ValrStatusTypes.FAILED
                  filled -> ValrStatusTypes.FILLED
                  else -> ValrStatusTypes.PLACED
                },
            stopPrice = stopPrice,
            customerOrderId = customerOrderId,
            createdAt = now(),
            failedReason = reason,
            averagePrice =
                if (if (reason == null) filled else tradedBeforeFailing.signum() > 0) fillPrice
                else BigDecimal.ZERO,
        )
    orders += held
    return ValrOrderCreatedResponse(id = held.id)
  }

  /** A limit order rests. As on VALR, the name of its type shows the option it was placed with. */
  override suspend fun submitLimitOrder(
      credential: Credential.ApiKey,
      newOrder: ValrLimitOrderNew,
  ): ValrOrderCreatedResponse {
    limits += newOrder
    called("submitLimitOrder", credential, newOrder)
    val type =
        when {
          newOrder.postOnly -> ValrOrderTypes.LIMIT_POST_ONLY
          newOrder.reduceOnly == true -> ValrOrderTypes.LIMIT_REDUCE_ONLY
          else -> ValrOrderTypes.LIMIT
        }
    exchange?.let {
      return it.place(
          request = newOrder,
          pairSymbol = newOrder.pair,
          side = newOrder.side,
          type = type,
          price = newOrder.price,
          baseAmount = newOrder.quantity,
          quoteAmount = null,
          customerOrderId = newOrder.customerOrderId,
          timeInForce = newOrder.timeInForce,
          postOnly = newOrder.postOnly)
    }
    return place(
        request = newOrder,
        pair = newOrder.pair,
        side = newOrder.side,
        type = type,
        price = newOrder.price,
        quantity = newOrder.quantity,
        customerOrderId = newOrder.customerOrderId)
  }

  /** A stop limit order waits on its stop price. */
  override suspend fun submitStopLimitOrder(
      credential: Credential.ApiKey,
      newOrder: ValrStopLimitOrderNew,
  ): ValrOrderCreatedResponse {
    stops += newOrder
    called("submitStopLimitOrder", credential, newOrder)
    val type =
        when (newOrder.type) {
          ValrStopType.STOP_LOSS_LIMIT -> ValrOrderTypes.STOP_LOSS_LIMIT
          ValrStopType.TAKE_PROFIT_LIMIT -> ValrOrderTypes.TAKE_PROFIT_LIMIT
        }
    exchange?.let {
      return it.place(
          request = newOrder,
          pairSymbol = newOrder.pair,
          side = newOrder.side,
          type = type,
          price = newOrder.price,
          baseAmount = newOrder.quantity,
          quoteAmount = null,
          customerOrderId = newOrder.customerOrderId,
          stopPrice = newOrder.stopPrice,
          timeInForce = newOrder.timeInForce)
    }
    return place(
        request = newOrder,
        pair = newOrder.pair,
        side = newOrder.side,
        type = type,
        price = newOrder.price,
        quantity = newOrder.quantity,
        customerOrderId = newOrder.customerOrderId,
        stopPrice = newOrder.stopPrice)
  }

  /**
   * A market order fills at [fillPrice]. As on VALR, an order placed by quote amount reports that
   * amount as its original price, and one placed by base amount reports an original price of zero.
   */
  override suspend fun submitMarketOrder(
      credential: Credential.ApiKey,
      newOrder: ValrMarketOrderNew,
  ): ValrOrderCreatedResponse {
    markets += newOrder
    called("submitMarketOrder", credential, newOrder)
    val quote = newOrder.quoteAmount
    val type =
        if (newOrder.reduceOnly == true) ValrOrderTypes.MARKET_REDUCE_ONLY
        else ValrOrderTypes.MARKET
    exchange?.let {
      return it.place(
          request = newOrder,
          pairSymbol = newOrder.pair,
          side = newOrder.side,
          type = type,
          price = null,
          baseAmount = newOrder.baseAmount,
          quoteAmount = quote,
          customerOrderId = newOrder.customerOrderId,
          timeInForce = newOrder.timeInForce)
    }
    return place(
        request = newOrder,
        pair = newOrder.pair,
        side = newOrder.side,
        type = type,
        price = quote ?: BigDecimal.ZERO,
        quantity = newOrder.baseAmount ?: quote!!.divide(fillPrice, 8, RoundingMode.DOWN),
        customerOrderId = newOrder.customerOrderId,
        filled = true)
  }

  override suspend fun orderStatus(
      credential: Credential.ApiKey,
      request: ValrOrderRequest,
  ): ValrStatusOrder {
    called("orderStatus", credential, request)
    request.orderId?.let { exchange?.fireAtTouch(it) }
    return orders.firstOrNull { it.pair == request.pair && it.id == request.orderId }?.toStatus()
        ?: throw noSuchOrder()
  }

  /** The newest order of the pair with this ID, because an ID is unique only among open orders. */
  override suspend fun orderStatusByCustomerOrderId(
      credential: Credential.ApiKey,
      pair: Instrument,
      customerOrderId: String,
  ): ValrStatusOrder {
    called("orderStatusByCustomerOrderId", credential, customerOrderId)
    return orders
        .lastOrNull { it.pair == pair.toValrSymbol() && it.customerOrderId == customerOrderId }
        ?.toStatus() ?: throw noSuchOrder()
  }

  override suspend fun openOrders(credential: Credential.ApiKey): List<ValrOpenOrder> {
    called("openOrders", credential)
    return working().map { it.toOpen() }
  }

  /**
   * Every stored order within the requested times and statuses, newest first by creation time. An
   * order cancelled with nothing traded is listed only on request. A failed order is listed unless
   * the request excludes failures.
   */
  override suspend fun orderHistory(
      credential: Credential.ApiKey,
      market: Instrument?,
      skip: Int,
      limit: Int,
      startTime: Instant?,
      endTime: Instant?,
      statuses: List<String>?,
      excludeFailures: Boolean?,
      showZeroVolumeCancels: Boolean?,
  ): List<ValrHistoryOrder> {
    called("orderHistory", credential)
    historyRequests +=
        FakeValrHistoryRequest(
            market,
            skip,
            limit,
            startTime,
            endTime,
            statuses,
            excludeFailures,
            showZeroVolumeCancels)
    // VALR answered like this on 2026-11-29. It refuses the two flags together with statuses. If
    // statuses are given, it lists orders that were cancelled with nothing traded.
    if (statuses != null && (excludeFailures != null || showZeroVolumeCancels != null)) {
      throw valrStatusError(
          400,
          """{"code":-12023,"message":"excludeFailures and showZeroVolumeCancels is unsupported when statuses are specified"}""")
    }
    return orders
        .filter {
          (market == null || it.pair == market.toValrSymbol()) &&
              (startTime == null || it.createdAt >= startTime) &&
              (endTime == null || it.createdAt <= endTime) &&
              (statuses == null || it.status.uppercase() in statuses) &&
              (excludeFailures != true || it.status != ValrStatusTypes.FAILED) &&
              (statuses != null ||
                  showZeroVolumeCancels == true ||
                  it.status != ValrStatusTypes.CANCELLED ||
                  it.remaining < it.quantity)
        }
        .sortedByDescending { it.createdAt }
        .drop(skip)
        .take(limit)
        .map { it.toHistory() }
  }

  override suspend fun orderHistorySummary(
      credential: Credential.ApiKey,
      orderId: String,
  ): ValrHistoryOrder {
    called("orderHistorySummary", credential, orderId)
    return orders.firstOrNull { it.id == orderId }?.toHistory() ?: throw noSuchOrder()
  }

  /** Newest first, from [startTime] up to [endTime], both inclusive, and then by offset. */
  override suspend fun accountTradeHistory(
      credential: Credential.ApiKey,
      market: Instrument?,
      skip: Int,
      limit: Int,
      startTime: Instant?,
      endTime: Instant?,
  ): List<ValrAccountTrade> {
    called("accountTradeHistory", credential)
    tradesRequests += FakeValrTradesRequest(market, skip, limit, startTime, endTime)
    val inMarket = trades.filter { market == null || it.currencyPair == market.toValrSymbol() }
    return inMarket
        .filter { startTime == null || Instant.parse(it.tradedAt) >= startTime }
        .filter { endTime == null || Instant.parse(it.tradedAt) <= endTime }
        .drop(skip)
        .take(limit)
  }

  override suspend fun transactionHistory(
      credential: Credential.ApiKey,
      skip: Int,
      limit: Int,
      transactionTypes: List<String>?,
      currency: String?,
      startTime: Instant?,
      endTime: Instant?,
  ): List<ValrTransactionRecord> {
    called("transactionHistory", credential)
    transactionStarts += endTime to skip
    return transactions
        .filter { endTime == null || Instant.parse(it.eventAt) <= endTime }
        .drop(skip)
        .take(limit)
  }

  /** Accepts any order. VALR cancels it if it can, and does not report whether it did. */
  override suspend fun cancelOrder(credential: Credential.ApiKey, request: ValrOrderRequest) {
    cancels += request
    called("cancelOrder", credential, request)
    cancel(
        working().filter {
          it.pair == request.pair &&
              (if (request.orderId != null) it.id == request.orderId
              else it.customerOrderId == request.customerOrderId)
        })
  }

  private fun cancel(working: List<FakeValrOrder>) {
    for (order in working) {
      val cancelled = order.copy(status = ValrStatusTypes.CANCELLED)
      orders.replaceAll { if (it === order) cancelled else it }
      exchange?.cancelled(cancelled)
    }
  }

  private fun cancelWorking(pair: String?): List<ValrCancelledOrder> {
    val cancelled = working().filter { pair == null || it.pair == pair }
    cancel(cancelled)
    return cancelled.map { ValrCancelledOrder(it.id, it.customerOrderId) }
  }

  override suspend fun cancelAllOrders(credential: Credential.ApiKey): List<ValrCancelledOrder> {
    called("cancelAllOrders", credential)
    return cancelWorking(pair = null)
  }

  override suspend fun cancelAllOrdersForPair(
      credential: Credential.ApiKey,
      pair: Instrument,
  ): List<ValrCancelledOrder> {
    called("cancelAllOrdersForPair", credential, pair)
    return cancelWorking(pair.toValrSymbol())
  }

  /** The fake has no conditional orders, so there are none to cancel. */
  override suspend fun cancelAllConditionalOrders(
      credential: Credential.ApiKey
  ): List<ValrCancelledOrder> {
    called("cancelAllConditionalOrders", credential)
    return emptyList()
  }

  override suspend fun cancelAllConditionalOrdersForPair(
      credential: Credential.ApiKey,
      pair: Instrument,
  ): List<ValrCancelledOrder> {
    called("cancelAllConditionalOrdersForPair", credential, pair)
    return emptyList()
  }

  override suspend fun myBalances(credential: Credential.ApiKey): List<ValrAccount> {
    called("myBalances", credential)
    return balances()
  }

  override suspend fun accountMarginInformation(
      credential: Credential.ApiKey
  ): ValrAccountMarginInformation {
    called("accountMarginInformation", credential)
    return marginInformation()
  }

  override suspend fun accountMarginStatus(credential: Credential.ApiKey): ValrAccountMarginStatus {
    called("accountMarginStatus", credential)
    return marginStatus()
  }

  override suspend fun accountLeverageInformation(
      credential: Credential.ApiKey,
      market: Instrument,
  ): ValrAccountLeverageInformation {
    called("accountLeverageInformation", credential, market)
    return leverage(market)
  }

  override suspend fun setAccountLeverage(
      credential: Credential.ApiKey,
      market: Instrument,
      leverage: ValrSetLeverageRequest,
  ) {
    leverageSets += market to leverage
    called("setAccountLeverage", credential, leverage)
    exchange?.setLeverage(market.toValrSymbol(), leverage.leverageMultiple)
  }

  override suspend fun openFuturesPositions(credential: Credential.ApiKey): List<ValrPosition> {
    called("openFuturesPositions", credential)
    return positions()
  }

  override fun subscribeToAccount(
      credential: Credential.ApiKey
  ): Flow<NativeFeedSignal<ValrAccountSubMessage>> = flow {
    calls += "subscribeToAccount"
    // VALR refuses an unknown key in the connection request, so the refusal reads as a failure of
    // the socket.
    if (accountKey != null && credential.key != accountKey)
        throw checkNotNull(
            valrHandshakeRefusal(
                IllegalStateException("Handshake exception, expected status code 101 but was 401")))
    before("subscribeToAccount", null)
    emitAll(accountFeed())
  }

  private fun unused(call: String): Nothing = error("$call is not faked")

  override suspend fun openConditionalOrders(credential: Credential.ApiKey) =
      unused("openConditionalOrders")

  override suspend fun conditionalOrderStatus(
      credential: Credential.ApiKey,
      pair: Instrument,
      orderId: String,
  ) = unused("conditionalOrderStatus")

  override suspend fun openLoans(credential: Credential.ApiKey) = unused("openLoans")
}

/** VALR's refusal of a request that it cannot act on, with [message] as its text. */
fun valrRefusal(message: String): ExecutionHostException =
    valrStatusError(400, """{"code":-11,"message":"$message"}""")

/** A currency pair as VALR lists it, where a test can replace some values. */
fun valrPairFixture(
    symbol: String,
    base: String,
    quote: String,
    type: String = ValrCurrencyPairTypes.SPOT,
    active: Boolean = true,
    minBaseAmount: String = "0.0001",
    minQuoteAmount: String = "10",
    tickSize: String = "1",
    baseDecimalPlaces: Int = 8,
    initialMarginFraction: Double? = null,
) =
    ValrCurrencyPair(
        symbol = symbol,
        baseCurrency = base,
        quoteCurrency = quote,
        active = active,
        minBaseAmount = BigDecimal(minBaseAmount),
        maxBaseAmount = BigDecimal("100"),
        minQuoteAmount = BigDecimal(minQuoteAmount),
        maxQuoteAmount = BigDecimal("1000000"),
        tickSize = BigDecimal(tickSize),
        baseDecimalPlaces = baseDecimalPlaces,
        currencyPairType = type,
        marginTradingAllowed = initialMarginFraction != null,
        initialMarginFraction = initialMarginFraction)

/**
 * Three markets as VALR lists them: BTC/ZAR and BTC/USDT on spot, and the BTC/USDT perpetual. The
 * perpetual is sized to four decimal places and allows up to ten times leverage.
 */
fun FakeValrClient.withMarkets() {
  pairs =
      listOf(
          valrPairFixture("BTCZAR", "BTC", "ZAR"),
          valrPairFixture("BTCUSDT", "BTC", "USDT", tickSize = "0.01", minQuoteAmount = "5"),
          valrPairFixture(
              "BTCUSDTPERP",
              "BTC",
              "USDT",
              type = ValrCurrencyPairTypes.FUTURE,
              baseDecimalPlaces = 4,
              minQuoteAmount = "5",
              initialMarginFraction = 0.1))
}

private val fixtureJson =
    kotlinx.serialization.json.Json {
      ignoreUnknownKeys = true
      explicitNulls = false
    }

/**
 * A real answer of `/v2/margin/status`, which leaves out `marginFraction` if there is no position.
 */
fun marginInformationFixture(
    available: String = "190.204376441963171875",
    tradeReserved: String = "0",
    collateralized: String = "0",
    unrealised: String = "0",
    borrowed: String = "0",
    initialRequired: String = "0",
    exposure: String = "0",
    positionsAtEntry: String = "0",
    marginFraction: String? = null,
): ValrAccountMarginInformation =
    fixtureJson.decodeFromString(
        """{"initialMarginFraction":"0.1","totalLeveragedExposureInReference":"$exposure","collateralizedBalancesInReference":"$collateralized","referenceCurrency":"USDC",
          "initialRequiredInReference":"$initialRequired","availableInReference":"$available","maintenanceMarginFraction":"0.05","autoCloseMarginFraction":"0.03",
          "totalPositionsAtEntryInReference":"$positionsAtEntry","totalUnrealisedFuturesPnlInReference":"$unrealised","totalBorrowedInReference":"$borrowed","tradeReservedInReference":"$tradeReserved",
          ${marginFraction?.let { "\"marginFraction\":\"$it\"," } ?: ""}
          "defaultInitialMarginFraction":"0.1","defaultMaintenanceMarginFraction":"0.05","defaultAutoCloseMarginFraction":"0.03"}""")

fun valrPositionFixture(
    pair: String = "BTCUSDTPERP",
    side: ValrPositionSide = ValrPositionSide.buy,
    quantity: String = "1.5",
    averageEntryPrice: String = "50000",
    unrealisedPnl: String = "1500",
    positionId: String = "position-1",
) =
    ValrPosition(
        pair = pair,
        side = side,
        quantity = BigDecimal(quantity),
        realisedPnl = BigDecimal.ZERO,
        totalSessionEntryQuantity = BigDecimal(quantity),
        totalSessionValue = BigDecimal("75000"),
        sessionAverageEntryPrice = BigDecimal(averageEntryPrice),
        averageEntryPrice = BigDecimal(averageEntryPrice),
        unrealisedPnl = BigDecimal(unrealisedPnl),
        positionId = positionId)

fun valrAccountTradeFixture(
    id: String,
    orderId: String = "order-1",
    pair: String = "BTCUSDT",
    price: String = "50000",
    quantity: String = "0.25",
    fee: String = "0.0001",
    feeCurrency: String = "BTC",
    tradedAt: String = "2025-07-04T08:38:13.407Z",
) =
    ValrAccountTrade(
        price = BigDecimal(price),
        quantity = BigDecimal(quantity),
        currencyPair = pair,
        tradedAt = tradedAt,
        side = "buy",
        orderId = orderId,
        id = id,
        sequenceId = 1,
        fee = BigDecimal(fee),
        feeCurrency = feeCurrency)

/** The messages of a stream before it ended, and the error code it ended with. */
fun <T> collected(stream: Flow<T>): Pair<List<T>, String?> {
  val sent = mutableListOf<T>()
  val ended =
      runCatching { kotlinx.coroutines.runBlocking { stream.collect { sent += it } } }
          .exceptionOrNull()
  return sent to (ended as? ExecutionHostException)?.error?.code
}

/** Returns each of [answers] in turn, and then repeats the last one. */
fun <T> inTurn(vararg answers: T): () -> T {
  var next = 0
  return { answers[minOf(next++, answers.lastIndex)] }
}
