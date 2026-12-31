package io.plurex.sdk.provider.valr.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MergedOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderMerger
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.everyPage
import io.plurex.sdk.execution.isClosed
import io.plurex.sdk.execution.orderStream
import io.plurex.sdk.provider.valr.client.ValrAccountSubMessage
import io.plurex.sdk.provider.valr.client.ValrAccountTrade
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.symbolsToInstrumentsCovering
import io.plurex.sdk.provider.valr.client.valrInstrument
import io.plurex.sdk.provider.valr.host.orders.ValrOrders
import io.plurex.sdk.provider.valr.host.orders.toOrder
import io.plurex.sdk.provider.valr.host.orders.toOrderId
import io.plurex.sdk.provider.valr.host.orders.withTrades
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * How many closed orders a stream remembers, so that a late push for one of them changes nothing.
 */
private const val MAX_REMEMBERED_CLOSED = 10_000

/**
 * Changes to an account's orders on VALR, over a separate account stream. The stream is live once
 * VALR has authenticated it. A status push has an order's identity, type and state. A trade push
 * has the traded size, the price and the fee. The traded fields of an order therefore come only
 * from its trades. An order that closes is read in full, like any closed order.
 */
class ValrOrderStream(
    private val client: ValrClientApi,
    private val orders: ValrOrders,
) {
  /** Each collection has its own merger, because a merger holds the state of one socket. */
  fun subscribe(credential: Credential.ApiKey): Flow<OrderStreamMessage> = flow {
    emitAll(
        orderStream(
            native = client.subscribeToAccount(credential),
            openOrders = {
              everyPage { cursor -> orders.listOpen(credential, OrdersScope.Global, cursor) }
            },
            merger = ValrOrderMerger(client, orders, credential),
        ))
  }
}

/**
 * Merges VALR's pushes into orders. A status is combined with the trades that the stream already
 * has, and a trade is added to its order. Pairs are converted to markets as in the listings, so an
 * order is the same in the stream and in the listings. A pair that VALR does not list ends the
 * stream with an error.
 *
 * An order of a type that this host does not know is left out, as it is from the closed orders.
 * This host could not have placed it, and it does not end the stream.
 */
internal class ValrOrderMerger(
    private val client: ValrClientApi,
    private val orders: ValrOrders,
    private val credential: Credential.ApiKey,
) : OrderMerger<ValrAccountSubMessage> {
  private val tradesByOrder = mutableMapOf<String, MutableMap<String, ValrAccountTrade>>()
  private val closed = LinkedHashSet<String>()

  override suspend fun merge(
      message: ValrAccountSubMessage,
      cached: (orderId: String) -> Order?,
  ): List<MergedOrder> {
    val symbols = message.pairSymbols()
    if (symbols.isEmpty()) return emptyList()
    val instruments = client.symbolsToInstrumentsCovering(symbols)
    return when (message) {
      is ValrAccountSubMessage.OrderStatusUpdate -> {
        val native = message.data
        val instrument =
            instruments.valrInstrument(message.currencyPairSymbol ?: native.currencyPair)
        val status = native.toOrder(instrument) ?: return emptyList()
        listOfNotNull(
            mergeStatus(status, cached(status.id))?.let {
              MergedOrder(
                  order = it,
                  rejection =
                      if (it.state == OrderState.REJECTED)
                          OrderChange.Rejected(nativeDescription = native.failedReason.orNull())
                      else null,
                  nativeType = native.orderStatusType.orNull())
            })
      }
      is ValrAccountSubMessage.OpenOrdersUpdate ->
          message.data.mapNotNull { open ->
            val status = open.toOrder(instruments.valrInstrument(open.currencyPair))
            mergeStatus(status, cached(status.id))?.let {
              MergedOrder(it, nativeType = open.status.orNull())
            }
          }
      is ValrAccountSubMessage.NewAccountTrade -> {
        val instrument =
            instruments.valrInstrument(message.currencyPairSymbol ?: message.data.currencyPair)
        listOfNotNull(mergeTrade(message.data, instrument, cached))
      }
      is ValrAccountSubMessage.NewAccountHistoryRecord -> emptyList()
    }
  }

  /**
   * Merges a status push. The traded fields that the stream already has are kept. If a new order
   * has already traded, they are read from its trades. An order that closes is read in full. A push
   * for an order that has already closed changes nothing.
   */
  private suspend fun mergeStatus(status: Order, previous: Order?): Order? {
    if (status.id in closed) return null
    val order =
        when {
          status.state.isClosed() -> closedAs(status)
          previous != null -> status.withTradedFrom(previous)
          status.sizeTraded.signum() > 0 -> orders.withLiveTrades(credential, status)
          else -> status
        }
    if (order.state.isClosed()) close(order.id)
    return order
  }

  /**
   * Reads the closed order of [status] in full, for its fees and average price. If it cannot be
   * read, returns the status itself. A read made too soon can still show the order as working. The
   * pushed state is then kept, because the push is proof that the order closed.
   */
  private suspend fun closedAs(status: Order): Order {
    val read = read(status.id) ?: return status
    return if (read.state.isClosed()) read else read.copy(state = status.state)
  }

  /**
   * Adds a trade to its order. Trades are stored by ID, so a trade that is pushed twice changes
   * nothing. An order first seen through a trade is read in full. For an order that had traded
   * before the stream opened, its earlier trades are read first.
   */
  private suspend fun mergeTrade(
      trade: ValrAccountTrade,
      instrument: Instrument,
      cached: (orderId: String) -> Order?,
  ): MergedOrder? {
    val orderId = trade.orderId.toOrderId(instrument)
    if (orderId in closed) return null
    val previous = cached(orderId)
    if (previous == null) {
      val read = read(orderId) ?: return null
      if (read.state.isClosed()) close(orderId)
      else tradesByOrder.getOrPut(orderId) { mutableMapOf() }[trade.id] = trade
      return MergedOrder(read)
    }
    val trades =
        tradesByOrder.getOrPut(orderId) {
          if (previous.sizeTraded.signum() > 0)
              orders.orderTrades(credential, previous).associateByTo(mutableMapOf()) { it.id }
          else mutableMapOf()
        }
    trades[trade.id] = trade
    val order = previous.withTrades(trades.values).filledWhenComplete()
    if (order.state.isClosed()) close(orderId)
    return MergedOrder(order)
  }

  /**
   * Reads the order by its ID. Returns null if the account has no such order, if this host does not
   * know its type, or if the read failed. The stream then continues without the order, and its next
   * push reads it again.
   */
  private suspend fun read(orderId: String): Order? =
      try {
        orders.find(credential, OrderIdentifier.ById(orderId))
      } catch (e: ExecutionHostException) {
        null
      }

  private fun close(orderId: String) {
    tradesByOrder.remove(orderId)
    closed.add(orderId)
    if (closed.size > MAX_REMEMBERED_CLOSED) closed.remove(closed.first())
  }
}

/** The VALR pairs that a push names. Their markets are looked up before the push is merged. */
private fun ValrAccountSubMessage.pairSymbols(): List<String> =
    when (this) {
      is ValrAccountSubMessage.OpenOrdersUpdate -> data.map { it.currencyPair }
      is ValrAccountSubMessage.OrderStatusUpdate -> listOf(currencyPairSymbol ?: data.currencyPair)
      is ValrAccountSubMessage.NewAccountTrade -> listOf(currencyPairSymbol ?: data.currencyPair)
      is ValrAccountSubMessage.NewAccountHistoryRecord -> emptyList()
    }

private fun Order.withTradedFrom(previous: Order): Order =
    copy(
        sizeTraded = previous.sizeTraded,
        averagePrice = previous.averagePrice,
        totalFees = previous.totalFees)

/**
 * Marks an order as filled if its trades cover its size, so that its last fill reports that state.
 */
private fun Order.filledWhenComplete(): Order {
  val size =
      when (val type = type) {
        is Order.Limit -> type.size
        is Order.TriggerLimit -> type.size
        is Order.Market,
        is Order.TriggerMarket -> return this
      }
  return if (sizeTraded >= size) copy(state = OrderState.FILLED) else this
}

/** The text from VALR, or null if it is blank. */
private fun String?.orNull(): String? = this?.takeIf { it.isNotBlank() }
