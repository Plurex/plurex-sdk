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

/** VALR's words for an order it fails because the account cannot fund it. */
const val VALR_INSUFFICIENT_BALANCE = "Insufficient Balance"

/** VALR's words for a post only order it fails because it would have traded. */
const val VALR_POST_ONLY_MATCHED = "Post only cancelled as it would have matched"

/** VALR's words for a fill or kill order it fails because it could not fill whole. */
const val VALR_FILL_OR_KILL_UNFILLED = "Fill Or Kill order not fully filled and therefore cancelled"

/** The fake's own words for an order whose customer order ID an open order has. */
const val VALR_DUPLICATE_CUSTOMER_ORDER_ID = "Order with the same customerOrderId is already open"

/** The account's one net position in a perpetual. */
data class FakeValrHeldPosition(
    val id: String,
    val side: ValrPositionSide,
    val quantity: BigDecimal,
    val averageEntryPrice: BigDecimal,
)

/**
 * The account a [FakeValrClient] trades on, kept as a small VALR would keep it. Once it is made the
 * client's orders are funded, matched and reported from here:
 * - an order is failed when the account cannot fund it, when an open order has its customer order
 *   ID, when it is post only and would trade, or when it is fill or kill and would not. VALR has
 *   two ways of saying so, and [refusesInResponse] chooses: it answers the request itself with a
 *   400 and its reason, or it accepts the request and the order then reads failed. Either way the
 *   failed order is held and its status pushed;
 * - a market order, and a limit order priced through the top of [book], fills whole at the top of
 *   the book, as a taker, and any other limit order rests, or is cancelled when it is immediate or
 *   cancel;
 * - a fill is an account trade with its fee, moves the balances or the perpetual's one net
 *   position, and writes the records the transaction history then lists;
 * - leverage is kept for each perpetual as it is set;
 * - and each of these is pushed on every account stream that is open, as VALR pushes it.
 */
class FakeValrExchange(
    private val client: FakeValrClient,
    /** The best bid and ask of a pair, by VALR's symbol. */
    private val book: (pair: String) -> TopOfBook,
    funds: Map<String, String>,
    private val spotFeeRate: BigDecimal = BigDecimal("0.001"),
    private val futuresFeeRate: BigDecimal = BigDecimal("0.0005"),
    private val initialLeverage: Int = 5,
    /** Whether an order VALR fails is refused in the answer to its request, or only read failed. */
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

  /** What the account holds of each currency, whether or not an order reserves it. */
  fun funds(): Map<String, BigDecimal> = totals.toMap()

  /** The positions held, by pair. */
  fun heldPositions(): Map<String, FakeValrHeldPosition> = held.toMap()

  fun leverageOf(pair: String): Int = multiples[pair] ?: initialLeverage

  fun setLeverage(pair: String, multiple: Int) {
    multiples[pair] = multiple
  }

  private fun pair(symbol: String): ValrCurrencyPair = client.pairs.first { it.symbol == symbol }

  private fun ValrCurrencyPair.isFuture() = currencyPairType == ValrCurrencyPairTypes.FUTURE

  private fun touch(pair: String, side: ValrMarketSide): BigDecimal? =
      book(pair).let { if (side == ValrMarketSide.BUY) it.ask else it.bid }

  /** What a perpetual's position is valued at: the middle of its book. */
  private fun mark(pair: String): BigDecimal? {
    val top = book(pair)
    val bid = top.bid ?: top.ask ?: return null
    val ask = top.ask ?: bid
    return (bid + ask).divide(BigDecimal(2))
  }

  /** What the open spot orders hold back of a currency: a buy its cost, a sell what it sells. */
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

  /** `/v1/account/balances`: every currency the account has, with what its orders reserve. */
  fun balances(): List<ValrAccount> =
      totals.map { (currency, total) ->
        val reserved = reserved(currency)
        ValrAccount(currency, available = total - reserved, reserved = reserved, total = total)
      }

  /** `/v1/positions/open`: the one net position of each perpetual, and none where it is flat. */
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

  /** The margin the positions hold, and what the open orders in the perpetuals hold back. */
  private fun initialRequired(): BigDecimal =
      held.entries.sumOf { (pair, it) -> margin(it.quantity * it.averageEntryPrice, pair) }

  private fun tradeReserved(): BigDecimal =
      client
          .working()
          .filter { pair(it.pair).isFuture() }
          .sumOf { margin(it.price * it.remaining, it.pair) }

  /** The collateral the perpetuals are margined from: the dollar balances no spot order holds. */
  private fun collateral(): BigDecimal = COLLATERAL.sumOf { available(it) }

  private fun marginAvailable(): BigDecimal =
      (collateral() - initialRequired() - tradeReserved()).max(BigDecimal.ZERO)

  /** `/v2/margin/status`, which leaves `marginFraction` out while the account has no exposure. */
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
   * An account stream of its own, live as soon as it is collected, that then delivers each push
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
   * Takes an order as VALR takes one: it is accepted with an ID whatever becomes of it, and what
   * became of it is in its status. [price] is the limit price, null for a market order, which is
   * sized by [baseAmount] or by [quoteAmount].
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
    // A quote amount buys or sells what it is worth at the top of the book, in whole increments.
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
            // As VALR does, a market order placed by quote amount reports that amount as its
            // original price, and one placed by base amount an original price of zero.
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
        // Nothing to trade with: what is immediate is cancelled with nothing traded.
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
   * Fires the order if its stop price is at the touch, from the second read of it on, as if a trade
   * had come there. Its limit is taken to be through the touch.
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
   * Whether the account can fund the order: a spot buy from its quote balance and a spot sell from
   * its base balance, less what its open orders reserve, and an order in a perpetual from the
   * margin available, at the pair's leverage, for as much of it as does not reduce the position.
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

  /** Fills an order whole at [price], as the taker of one trade. */
  private fun fill(order: FakeValrOrder, pair: ValrCurrencyPair, price: BigDecimal) {
    val quantity = order.remaining
    val worth = price * quantity
    val buys = order.side == ValrMarketSide.BUY
    val at = client.now().toString()
    // VALR takes a spot fee from what the trade brings in, and a perpetual's from its quote.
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
   * A spot fill as VALR records it: one record, named for the order's type and side, that debits
   * what was paid, credits what was bought before the fee, and charges the fee.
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
   * A fill in a perpetual moves the one net position and no balance but the quote's: the fee is
   * charged, and what a reduced position made or lost is credited or debited, each as a record of
   * its own. As VALR answered on 2026-12-30, such a record names no pair, no order and no position.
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

  /** An order the client cancelled: its status is pushed, and then the open orders without it. */
  fun cancelled(order: FakeValrOrder) {
    pushStatus(order)
    pushOpenOrders()
  }

  /**
   * An order that filled at [at], before any stream was open, with its trade and its record as the
   * histories list them. It moves nothing the account holds now.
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

    /** The balances taken as collateral, each at one to the reference currency. */
    val COLLATERAL = listOf("USDC", "USDT")

    val MARKET_TYPES = setOf(ValrOrderTypes.MARKET, ValrOrderTypes.MARKET_REDUCE_ONLY)
  }
}
