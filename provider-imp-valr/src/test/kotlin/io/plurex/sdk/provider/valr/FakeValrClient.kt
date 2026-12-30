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

/** An order as the fake holds it, from which each of VALR's order shapes is made. */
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

/** What the order history was asked for. */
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

/** What the trade history was asked for. */
data class FakeValrTradesRequest(
    val market: Instrument?,
    val skip: Int,
    val limit: Int,
    val beforeId: String?,
    val startTime: Instant?,
)

/**
 * VALR's client with no VALR behind it. It answers the reads the markets, the portfolio, the
 * transactions and the settings make with what a test sets, and holds orders as a small VALR would:
 * an order placed is held, read, listed and cancelled. Like VALR it accepts an order before it has
 * decided on it, so one it fails is accepted and then reads failed, and it accepts a cancel of any
 * order, whether or not there is one to cancel. It counts the calls it gets.
 *
 * With no [exchange] nothing but a market order trades, at [fillPrice], and nothing is funded. A
 * [FakeValrExchange] gives it an account: balances, positions and leverage that orders move, trades
 * and records they write, and an account stream that pushes them.
 */
class FakeValrClient : ValrClientApi {
  var pairs: List<ValrCurrencyPair> = emptyList()

  /** The order types of each pair; null gives every pair a market and a limit order. */
  var marketOrderTypes: List<ValrMarketOrderTypes>? = null
  var summaries: List<ValrMarketSummary> = emptyList()

  /** The cached symbols, by default those of [pairs], and what a reload of them gives. */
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

  /** What the account stream delivers, from when it is collected. */
  var accountFeed: () -> Flow<NativeFeedSignal<ValrAccountSubMessage>> = {
    error("No account feed was set")
  }

  /** The key of the one account there is; any other is rejected. Null takes every key. */
  var accountKey: String? = null

  /** The orders held. A test may put orders here. */
  val orders = mutableListOf<FakeValrOrder>()

  /** The account the orders trade on, which a [FakeValrExchange] sets as it is made. */
  var exchange: FakeValrExchange? = null

  /** The ID of the next order placed. */
  fun nextOrderId(): String = "${orders.size + 1}"

  /** The time an order placed here is created at. */
  var now: () -> Instant = { Clock.System.now() }

  /** The reason VALR fails an order for after it has accepted it, or null to place it. */
  var failing: (request: Any) -> String? = { null }

  /** How much of an order that [failing] fails has traded before it does. */
  var tradedBeforeFailing: BigDecimal = BigDecimal.ZERO

  /** The price a market order fills at. */
  var fillPrice: BigDecimal = BigDecimal("60000")

  /** Called with each account call's name and request before it is answered, to fail it. */
  var before: (call: String, request: Any?) -> Unit = { _, _ -> }

  /** Every call made, by name. */
  val calls = mutableListOf<String>()

  /** What was asked of each command, whether or not it was then refused. */
  val limits = mutableListOf<ValrLimitOrderNew>()
  val stops = mutableListOf<ValrStopLimitOrderNew>()
  val markets = mutableListOf<ValrMarketOrderNew>()
  val cancels = mutableListOf<ValrOrderRequest>()
  val leverageSets = mutableListOf<Pair<Instrument, ValrSetLeverageRequest>>()

  val historyRequests = mutableListOf<FakeValrHistoryRequest>()
  val tradesRequests = mutableListOf<FakeValrTradesRequest>()
  val transactionCursors = mutableListOf<String?>()

  /** The orders held that are still working. */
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

  /** A limit order rests. VALR names its type for the option it was placed with. */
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
   * A market order fills at [fillPrice]. As VALR does, one placed by quote amount reports that
   * amount as its original price, and one placed by base amount an original price of zero.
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

  /** The newest order of the pair with the ID, since an ID is unique only among open orders. */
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
   * Every order held, newest created first, within the times and statuses asked for. An order
   * cancelled with nothing traded is listed only when it is asked for, and a failed order unless it
   * is asked not to be.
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
    // As VALR answered on 2026-11-29: the two flags are refused beside statuses, and with
    // statuses given an order cancelled with nothing traded is listed.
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

  /** Newest first: after the trade [beforeId] names, from [startTime], then by offset. */
  override suspend fun accountTradeHistory(
      credential: Credential.ApiKey,
      market: Instrument?,
      skip: Int,
      limit: Int,
      beforeId: String?,
      startTime: Instant?,
      endTime: Instant?,
  ): List<ValrAccountTrade> {
    called("accountTradeHistory", credential)
    tradesRequests += FakeValrTradesRequest(market, skip, limit, beforeId, startTime)
    val inMarket = trades.filter { market == null || it.currencyPair == market.toValrSymbol() }
    val older =
        if (beforeId == null) inMarket
        else inMarket.drop(inMarket.indexOfFirst { it.id == beforeId } + 1)
    return older
        .filter { startTime == null || Instant.parse(it.tradedAt) >= startTime }
        .drop(skip)
        .take(limit)
  }

  override suspend fun transactionHistory(
      credential: Credential.ApiKey,
      skip: Int,
      limit: Int,
      beforeId: String?,
      transactionTypes: List<String>?,
      currency: String?,
      startTime: Instant?,
      endTime: Instant?,
  ): List<ValrTransactionRecord> {
    called("transactionHistory", credential)
    transactionCursors += beforeId
    val older =
        if (beforeId == null) transactions
        else transactions.drop(transactions.indexOfFirst { it.id == beforeId } + 1)
    return older.drop(skip).take(limit)
  }

  /** Accepted whatever it names: VALR cancels what is there to cancel, and says no more. */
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

  /** The fake holds no conditional orders, so there are none to cancel. */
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
    // VALR refuses a key it does not know in the connection request, which is how the socket's
    // own failure reads.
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

/** VALR's refusal of a request it cannot act on, with its own words. */
fun valrRefusal(message: String): ExecutionHostException =
    valrStatusError(400, """{"code":-11,"message":"$message"}""")

/** A currency pair as VALR lists one, with only what a test varies replaced. */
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
 * Three markets as VALR lists them: BTC against ZAR and against USDT on spot, and the USDT
 * perpetual, which is sized to four places and takes up to ten times leverage.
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

/** The live `/v2/margin/status`, which leaves `marginFraction` out while flat. */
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

/** What a stream sent before it ended, and the code it ended with. */
fun <T> collected(stream: Flow<T>): Pair<List<T>, String?> {
  val sent = mutableListOf<T>()
  val ended =
      runCatching { kotlinx.coroutines.runBlocking { stream.collect { sent += it } } }
          .exceptionOrNull()
  return sent to (ended as? ExecutionHostException)?.error?.code
}

/** Answers with each of [answers] in turn, and with the last of them from then on. */
fun <T> inTurn(vararg answers: T): () -> T {
  var next = 0
  return { answers[minOf(next++, answers.lastIndex)] }
}
