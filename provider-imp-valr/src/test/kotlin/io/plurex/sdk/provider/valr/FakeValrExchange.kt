package io.plurex.sdk.provider.valr

import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.valr.client.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** VALR's message for an order that fails because the account cannot fund it. */
const val VALR_INSUFFICIENT_BALANCE = "Insufficient Balance"

/** VALR's message for a post only order that fails because it would have traded. */
const val VALR_POST_ONLY_MATCHED = "Post only cancelled as it would have matched"

/** VALR's message for a fill or kill order that fails because it could not fill completely. */
const val VALR_FILL_OR_KILL_UNFILLED = "Fill Or Kill order not fully filled and therefore cancelled"

/** The fake's own message for an order whose customer order ID is already used by an open order. */
const val VALR_DUPLICATE_CUSTOMER_ORDER_ID = "Order with the same customerOrderId is already open"

/** The account's net position in one perpetual. */
data class FakeValrHeldPosition(
    val id: String,
    val side: ValrPositionSide,
    val quantity: BigDecimal,
    val averageEntryPrice: BigDecimal,
)

/**
 * The account that a [FakeValrClient] trades on, which behaves like a small VALR. Once it is
 * created, it funds, matches and reports the client's orders:
 * - An order fails if the account cannot fund it, or if an open order has its customer order ID. A
 *   post only order also fails if it would trade, and a fill or kill order if it would not. VALR
 *   reports a failure in one of two ways, and [refusesInResponse] chooses which. It answers the
 *   request with a 400 and the reason, or it accepts the request and the order then reads as
 *   failed. In both cases the failed order is stored and its status is pushed.
 * - A market order, and a limit order priced through the top of [book], fills completely at the top
 *   of the book as a taker. Any other limit order rests, or is cancelled if it is immediate or
 *   cancel.
 * - A fill creates an account trade with a fee. It changes the balances or the net position of the
 *   perpetual, and adds records to the transaction history.
 * - The leverage of each perpetual is kept as it was set.
 * - Each of these changes is pushed on every open account stream, as VALR does.
 */
class FakeValrExchange(
    private val client: FakeValrClient,
    /** The best bid and ask of a pair, by VALR's symbol. */
    private val book: (pair: String) -> TopOfBook,
    funds: Map<String, String>,
    private val spotFeeRate: BigDecimal = BigDecimal("0.001"),
    private val futuresFeeRate: BigDecimal = BigDecimal("0.0005"),
    private val initialLeverage: Int = 5,
    /**
     * Whether VALR refuses a failed order in its answer to the request. If false, the order is
     * accepted and then reads as failed.
     */
    private val refusesInResponse: Boolean = false,
) {
  private val totals = funds.mapValuesTo(linkedMapOf()) { BigDecimal(it.value) }
  private val held = linkedMapOf<String, FakeValrHeldPosition>()
  private val multiples = mutableMapOf<String, Int>()
  private val feeds = CopyOnWriteArrayList<Channel<NativeFeedSignal<ValrAccountSubMessage>>>()
  private var sequence = 0L

  init {
    client.exchange = this
    client.balances = ::balances
    client.positions = ::positions
    client.marginInformation = ::marginInformation
    client.leverage = { ValrAccountLeverageInformation(leverageOf(it.toValrSymbol()).toDouble()) }
    client.accountFeed = ::feed
  }

  /** The account's total of each currency, including what orders reserve. */
  fun funds(): Map<String, BigDecimal> = totals.toMap()

  /** The open positions, by pair. */
  fun heldPositions(): Map<String, FakeValrHeldPosition> = held.toMap()

  fun leverageOf(pair: String): Int = multiples[pair] ?: initialLeverage

  fun setLeverage(pair: String, multiple: Int) {
    multiples[pair] = multiple
  }

  private fun pair(symbol: String): ValrCurrencyPair = client.pairs.first { it.symbol == symbol }

  private fun ValrCurrencyPair.isFuture() = currencyPairType == ValrCurrencyPairTypes.FUTURE

  private fun touch(pair: String, side: ValrMarketSide): BigDecimal? =
      book(pair).let { if (side == ValrMarketSide.BUY) it.ask else it.bid }

  /** The mark price of a perpetual, which is the middle of its book. */
  private fun mark(pair: String): BigDecimal? {
    val top = book(pair)
    val bid = top.bid ?: top.ask ?: return null
    val ask = top.ask ?: bid
    return (bid + ask).divide(BigDecimal(2))
  }

  /**
   * The amount of a currency that open spot orders reserve. A buy reserves its cost, and a sell the
   * amount it sells.
   */
  private fun reserved(currency: String): BigDecimal =
      client.working().sumOf { order ->
        val pair = pair(order.pair)
        when {
          pair.isFuture() -> BigDecimal.ZERO
          order.side == ValrMarketSide.BUY && pair.quoteCurrency == currency ->
              order.price * order.remaining
          order.side == ValrMarketSide.SELL && pair.baseCurrency == currency -> order.remaining
          else -> BigDecimal.ZERO
        }
      }

  private fun available(currency: String): BigDecimal =
      (totals[currency] ?: BigDecimal.ZERO) - reserved(currency)

  /**
   * `/v1/account/balances`: every currency of the account, with the amount that its orders reserve.
   */
  fun balances(): List<ValrAccount> =
      totals.map { (currency, total) ->
        val reserved = reserved(currency)
        ValrAccount(currency, available = total - reserved, reserved = reserved, total = total)
      }

  /**
   * `/v1/positions/open`: the net position of each perpetual. A perpetual without a position is
   * left out.
   */
  fun positions(): List<ValrPosition> =
      held.map { (pair, position) ->
        ValrPosition(
            pair = pair,
            side = position.side,
            quantity = position.quantity,
            realisedPnl = BigDecimal.ZERO,
            totalSessionEntryQuantity = position.quantity,
            totalSessionValue = position.quantity * position.averageEntryPrice,
            sessionAverageEntryPrice = position.averageEntryPrice,
            averageEntryPrice = position.averageEntryPrice,
            unrealisedPnl = unrealised(pair, position),
            positionId = position.id)
      }

  private fun unrealised(pair: String, position: FakeValrHeldPosition): BigDecimal {
    val move = (mark(pair) ?: position.averageEntryPrice) - position.averageEntryPrice
    return position.quantity * if (position.side == ValrPositionSide.buy) move else move.negate()
  }

  private fun margin(value: BigDecimal, pair: String): BigDecimal =
      value.divide(BigDecimal(leverageOf(pair)), 18, RoundingMode.UP).stripTrailingZeros()

  /** The margin of the positions, without what open orders in the perpetuals reserve. */
  private fun initialRequired(): BigDecimal =
      held.entries.sumOf { (pair, it) -> margin(it.quantity * it.averageEntryPrice, pair) }

  private fun tradeReserved(): BigDecimal =
      client
          .working()
          .filter { pair(it.pair).isFuture() }
          .sumOf { margin(it.price * it.remaining, it.pair) }

  /** The collateral of the perpetuals: the dollar balances that no spot order reserves. */
  private fun collateral(): BigDecimal = COLLATERAL.sumOf { available(it) }

  private fun marginAvailable(): BigDecimal =
      (collateral() - initialRequired() - tradeReserved()).max(BigDecimal.ZERO)

  /** `/v2/margin/status`, which leaves out `marginFraction` if the account has no exposure. */
  fun marginInformation(): ValrAccountMarginInformation {
    val exposure =
        held.entries.sumOf { (pair, it) -> it.quantity * (mark(pair) ?: it.averageEntryPrice) }
    val unrealised = held.entries.sumOf { (pair, it) -> unrealised(pair, it) }
    return ValrAccountMarginInformation(
        referenceCurrency = REFERENCE_CURRENCY,
        availableInReference = marginAvailable(),
        totalBorrowedInReference = BigDecimal.ZERO,
        collateralizedBalancesInReference = initialRequired(),
        tradeReservedInReference = tradeReserved(),
        initialRequiredInReference = initialRequired(),
        totalUnrealisedFuturesPnlInReference = unrealised,
        totalPositionsAtEntryInReference = held.values.sumOf { it.quantity * it.averageEntryPrice },
        totalLeveragedExposureInReference = exposure,
        autoCloseMarginFraction = BigDecimal("0.03"),
        marginFraction =
            if (exposure.signum() > 0)
                (collateral() + unrealised).divide(exposure, 18, RoundingMode.DOWN)
            else null,
        leverageMultiple = null)
  }

  /**
   * A separate account stream. It is live as soon as it is collected, and then delivers each push
   * made while it is open.
   */
  fun feed(): Flow<NativeFeedSignal<ValrAccountSubMessage>> = flow {
    val pushes = Channel<NativeFeedSignal<ValrAccountSubMessage>>(Channel.UNLIMITED)
    feeds += pushes
    try {
      emit(NativeFeedSignal.Live)
      for (push in pushes) emit(push)
    } finally {
      feeds -= pushes
    }
  }

  private fun push(message: ValrAccountSubMessage) {
    feeds.forEach { it.trySend(NativeFeedSignal.Message(message)) }
  }

  private fun pushStatus(order: FakeValrOrder) =
      push(ValrAccountSubMessage.OrderStatusUpdate(order.toStatus(), order.pair))

  private fun pushOpenOrders() =
      push(ValrAccountSubMessage.OpenOrdersUpdate(client.working().map { it.toOpen() }))

  /**
   * Accepts an order as VALR does. The order always gets an ID, and its status shows the result.
   * [price] is the limit price, or null for a market order. A market order is sized by [baseAmount]
   * or by [quoteAmount].
   */
  fun place(
      request: Any,
      pairSymbol: String,
      side: ValrMarketSide,
      type: String,
      price: BigDecimal?,
      baseAmount: BigDecimal?,
      quoteAmount: BigDecimal?,
      customerOrderId: String?,
      stopPrice: BigDecimal? = null,
      timeInForce: ValrTimeInForce? = null,
      postOnly: Boolean = false,
  ): ValrOrderCreatedResponse {
    val pair = pair(pairSymbol)
    val touch = touch(pairSymbol, side)
    val isMarket = price == null
    // A quote amount is converted to a size at the top of the book, rounded down to the size
    // increment.
    val quantity =
        baseAmount
            ?: quoteAmount!!.divide(
                touch ?: BigDecimal.ONE, pair.baseDecimalPlaces, RoundingMode.DOWN)
    val crosses =
        stopPrice == null &&
            touch != null &&
            (price == null || if (side == ValrMarketSide.BUY) price >= touch else price <= touch)
    val reason =
        client.failing(request)
            ?: when {
              customerOrderId != null &&
                  client.working().any { it.customerOrderId == customerOrderId } ->
                  VALR_DUPLICATE_CUSTOMER_ORDER_ID
              !funded(pair, side, price ?: touch, quantity, quoteAmount.takeIf { isMarket }) ->
                  VALR_INSUFFICIENT_BALANCE
              postOnly && crosses -> VALR_POST_ONLY_MATCHED
              timeInForce == ValrTimeInForce.FOK && !crosses -> VALR_FILL_OR_KILL_UNFILLED
              else -> null
            }
    val order =
        FakeValrOrder(
            id = client.nextOrderId(),
            pair = pairSymbol,
            side = side,
            type = type,
            // As on VALR, a market order placed by quote amount reports that amount as its original
            // price. One placed by base amount reports an original price of zero.
            price = price ?: quoteAmount ?: BigDecimal.ZERO,
            quantity = quantity,
            status = if (reason != null) ValrStatusTypes.FAILED else ValrStatusTypes.PLACED,
            stopPrice = stopPrice,
            customerOrderId = customerOrderId,
            createdAt = client.now(),
            failedReason = reason,
        )
    client.orders += order
    when {
      reason != null -> {
        pushStatus(order)
        if (refusesInResponse) throw valrRefusal(reason)
      }
      crosses -> fill(order, pair, touch!!)
      isMarket || (stopPrice == null && timeInForce == ValrTimeInForce.IOC) -> {
        // There is nothing to trade with, so an immediate order is cancelled with nothing traded.
        val cancelled = order.copy(status = ValrStatusTypes.CANCELLED)
        client.orders[client.orders.lastIndex] = cancelled
        pushStatus(cancelled)
      }
      else -> {
        pushStatus(order)
        pushOpenOrders()
      }
    }
    return ValrOrderCreatedResponse(id = order.id)
  }

  private val readBefore = mutableSetOf<String>()

  /**
   * Fires the order if its stop price is within the best bid and ask, as if a trade had happened
   * there. This happens from the second read of the order on. The limit price is not checked: the
   * order always fills.
   */
  fun fireAtTouch(orderId: String) {
    val order = client.orders.find { it.id == orderId } ?: return
    val stop = order.stopPrice ?: return
    val top = book(order.pair)
    val bid = top.bid ?: return
    val ask = top.ask ?: return
    if (!order.isOpen() || stop !in bid..ask || readBefore.add(orderId)) return
    fill(order, pair(order.pair), if (order.side == ValrMarketSide.BUY) ask else bid)
    pushOpenOrders()
  }

  /**
   * Whether the account can fund the order. A spot buy uses the quote balance and a spot sell the
   * base balance, less what open orders reserve. An order in a perpetual uses the available margin,
   * at the pair's leverage. The part of it that reduces the position needs no margin.
   */
  private fun funded(
      pair: ValrCurrencyPair,
      side: ValrMarketSide,
      price: BigDecimal?,
      quantity: BigDecimal,
      quoteAmount: BigDecimal?,
  ): Boolean {
    val worth = quoteAmount ?: (price ?: BigDecimal.ZERO) * quantity
    if (!pair.isFuture())
        return if (side == ValrMarketSide.BUY) worth <= available(pair.quoteCurrency)
        else quantity <= available(pair.baseCurrency)
    val position = held[pair.symbol]
    val reduces = position != null && position.side != side.positionSide()
    val opening = if (reduces) (quantity - position!!.quantity).max(BigDecimal.ZERO) else quantity
    return margin((price ?: BigDecimal.ZERO) * opening, pair.symbol) <= marginAvailable()
  }

  /** Fills an order completely at [price], as the taker of one trade. */
  private fun fill(order: FakeValrOrder, pair: ValrCurrencyPair, price: BigDecimal) {
    val quantity = order.remaining
    val worth = price * quantity
    val buys = order.side == ValrMarketSide.BUY
    val at = client.now().toString()
    // VALR takes a spot fee from the currency received, and a perpetual's fee from its quote
    // currency.
    val (fee, feeCurrency) =
        when {
          pair.isFuture() -> worth * futuresFeeRate to pair.quoteCurrency
          buys -> quantity * spotFeeRate to pair.baseCurrency
          else -> worth * spotFeeRate to pair.quoteCurrency
        }
    val trade =
        ValrAccountTrade(
            price = price,
            quantity = quantity,
            currencyPair = pair.symbol,
            tradedAt = at,
            takerSide = order.side.name.lowercase(),
            side = order.side.name.lowercase(),
            orderId = order.id,
            id = "trade-${++sequence}",
            sequenceId = sequence,
            fee = fee,
            feeCurrency = feeCurrency)
    val filled =
        order.copy(
            remaining = BigDecimal.ZERO,
            status = ValrStatusTypes.FILLED,
            averagePrice = price,
            totalFee = fee,
            feeCurrency = feeCurrency)
    client.orders.replaceAll { if (it.id == order.id) filled else it }
    client.trades = listOf(trade) + client.trades

    val records =
        if (pair.isFuture()) futuresRecords(filled, pair, price, quantity, fee, at)
        else listOf(spotRecord(filled, pair, quantity, worth, fee, feeCurrency, price, at))
    client.transactions = records.asReversed() + client.transactions

    push(ValrAccountSubMessage.NewAccountTrade(trade, pair.symbol))
    pushStatus(filled)
    records.forEach { push(ValrAccountSubMessage.NewAccountHistoryRecord(it)) }
  }

  private fun post(currency: String, amount: BigDecimal) {
    totals[currency] = (totals[currency] ?: BigDecimal.ZERO) + amount
  }

  /**
   * The record of a spot fill in VALR's format. Its name comes from the order's type and side. It
   * debits the amount paid, credits the amount received before the fee, and charges the fee.
   */
  private fun spotRecord(
      order: FakeValrOrder,
      pair: ValrCurrencyPair,
      quantity: BigDecimal,
      worth: BigDecimal,
      fee: BigDecimal,
      feeCurrency: String,
      price: BigDecimal,
      at: String,
  ): ValrTransactionRecord {
    val buys = order.side == ValrMarketSide.BUY
    val (debit, credit) =
        if (buys) (pair.quoteCurrency to worth) to (pair.baseCurrency to quantity)
        else (pair.baseCurrency to quantity) to (pair.quoteCurrency to worth)
    post(debit.first, debit.second.negate())
    post(credit.first, credit.second)
    post(feeCurrency, fee.negate())
    val kind = if (order.type in MARKET_TYPES) "MARKET" else "LIMIT"
    val way = if (buys) "BUY" else "SELL"
    return ValrTransactionRecord(
        id = "record-${++sequence}",
        transactionType =
            ValrTransactionTypeInfo(
                "${kind}_$way",
                "${kind.lowercase().replaceFirstChar(Char::uppercase)} ${way.lowercase().replaceFirstChar(Char::uppercase)}"),
        debitCurrency = debit.first,
        debitValue = debit.second,
        creditCurrency = credit.first,
        creditValue = credit.second,
        feeCurrency = feeCurrency,
        feeValue = fee,
        eventAt = at,
        additionalInfo =
            ValrTransactionAdditionalInfo(
                currencyPairSymbol = pair.symbol, orderId = order.id, costPerCoin = price))
  }

  /**
   * The records of a fill in a perpetual. The fill changes the net position, and no balance except
   * the quote currency. The fee is one record. If the position was reduced, its profit or loss is
   * another. VALR's records of this kind name no pair, order or position, as seen on 2026-12-30.
   */
  private fun futuresRecords(
      order: FakeValrOrder,
      pair: ValrCurrencyPair,
      price: BigDecimal,
      quantity: BigDecimal,
      fee: BigDecimal,
      at: String,
  ): List<ValrTransactionRecord> {
    val side = order.side.positionSide()
    val before = held[pair.symbol]
    val records = mutableListOf<ValrTransactionRecord>()
    var opened = quantity
    if (before != null && before.side != side) {
      val closed = quantity.min(before.quantity)
      opened = quantity - closed
      val move = price - before.averageEntryPrice
      val made = closed * if (before.side == ValrPositionSide.buy) move else move.negate()
      if (closed.compareTo(before.quantity) == 0) held.remove(pair.symbol)
      else held[pair.symbol] = before.copy(quantity = before.quantity - closed)
      if (made.signum() != 0) {
        post(pair.quoteCurrency, made)
        val profit = made.signum() > 0
        records +=
            ValrTransactionRecord(
                id = "record-${++sequence}",
                transactionType =
                    if (profit) ValrTransactionTypeInfo("FUTURES_PNL_PROFIT", "Futures PnL Profit")
                    else ValrTransactionTypeInfo("FUTURES_PNL_LOSS", "Futures PnL Loss"),
                debitCurrency = pair.quoteCurrency.takeIf { !profit },
                debitValue = made.abs().takeIf { !profit },
                creditCurrency = pair.quoteCurrency.takeIf { profit },
                creditValue = made.takeIf { profit },
                eventAt = at)
      }
    } else if (before != null) {
      opened = BigDecimal.ZERO
      val total = before.quantity + quantity
      held[pair.symbol] =
          before.copy(
              quantity = total,
              averageEntryPrice =
                  (before.quantity * before.averageEntryPrice + quantity * price).divide(
                      total, 18, RoundingMode.HALF_UP))
    }
    if (opened.signum() > 0) {
      val position = FakeValrHeldPosition("position-${++sequence}", side, opened, price)
      held[pair.symbol] = position
    }
    post(pair.quoteCurrency, fee.negate())
    records +=
        ValrTransactionRecord(
            id = "record-${++sequence}",
            transactionType = ValrTransactionTypeInfo("FUTURES_TRADE_FEE", "Futures Trade Fee"),
            feeCurrency = pair.quoteCurrency,
            feeValue = fee,
            eventAt = at)
    return records
  }

  /**
   * Handles an order that the client cancelled. Pushes its status, and then the remaining open
   * orders.
   */
  fun cancelled(order: FakeValrOrder) {
    pushStatus(order)
    pushOpenOrders()
  }

  /**
   * Adds an order that filled at [at], before any stream was open, with its trade and its record in
   * the histories. It does not change what the account holds now.
   */
  fun filledBefore(
      id: String,
      pairSymbol: String,
      at: Instant,
      price: BigDecimal = BigDecimal("50000"),
      quantity: BigDecimal = BigDecimal("0.001"),
  ) {
    val pair = pair(pairSymbol)
    val fee = quantity * spotFeeRate
    client.orders +=
        FakeValrOrder(
            id = id,
            pair = pairSymbol,
            side = ValrMarketSide.BUY,
            type = ValrOrderTypes.LIMIT,
            price = price,
            quantity = quantity,
            remaining = BigDecimal.ZERO,
            status = ValrStatusTypes.FILLED,
            createdAt = at,
            averagePrice = price,
            totalFee = fee,
            feeCurrency = pair.baseCurrency)
    val trade =
        ValrAccountTrade(
            price = price,
            quantity = quantity,
            currencyPair = pairSymbol,
            tradedAt = at.toString(),
            takerSide = "sell",
            side = "buy",
            orderId = id,
            id = "trade-of-$id",
            sequenceId = ++sequence,
            fee = fee,
            feeCurrency = pair.baseCurrency)
    val record =
        ValrTransactionRecord(
            id = "record-of-$id",
            transactionType = ValrTransactionTypeInfo("LIMIT_BUY", "Limit Buy"),
            debitCurrency = pair.quoteCurrency,
            debitValue = price * quantity,
            creditCurrency = pair.baseCurrency,
            creditValue = quantity,
            feeCurrency = pair.baseCurrency,
            feeValue = fee,
            eventAt = at.toString(),
            additionalInfo =
                ValrTransactionAdditionalInfo(
                    currencyPairSymbol = pairSymbol, orderId = id, costPerCoin = price))
    // Both histories are newest first.
    client.trades = (client.trades + trade).sortedByDescending { Instant.parse(it.tradedAt) }
    client.transactions =
        (client.transactions + record).sortedByDescending { Instant.parse(it.eventAt) }
  }

  private fun ValrMarketSide.positionSide(): ValrPositionSide =
      if (this == ValrMarketSide.BUY) ValrPositionSide.buy else ValrPositionSide.sell

  private companion object {
    /** The currency VALR values an account's margin in. */
    const val REFERENCE_CURRENCY = "USDC"

    /**
     * The currencies that count as collateral. Each is valued at one unit of the reference
     * currency.
     */
    val COLLATERAL = listOf("USDC", "USDT")

    val MARKET_TYPES = setOf(ValrOrderTypes.MARKET, ValrOrderTypes.MARKET_REDUCE_ONLY)
  }
}
