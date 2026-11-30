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

/** How many orders a stream remembers having seen close, so that a late push changes nothing. */
private const val MAX_REMEMBERED_CLOSED = 10_000

/**
 * An account's orders on VALR as they change, from an account stream of their own, which is live
 * once VALR has authenticated it. A status push carries an order's identity, type and state; a
 * trade carries what was traded, its fee and its price. So what an order has traded comes only from
 * its trades, and an order that closes is read in full, as the host reads any closed order.
 */
class ValrOrderStream(
    private val client: ValrClientApi,
    private val orders: ValrOrders,
) {
  /** Each collection merges on its own: what a merger holds is of one socket. */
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
 * Merges VALR's pushes into orders: a status with the trades the stream already has, and a trade
 * into the order it is of. An order is in the market its pair is listed as, so the stream's orders
 * and the listings' are one, and a pair VALR lists nowhere fails the stream.
 *
 * An order of a type this host does not know is left out of the stream, as it is left out of the
 * closed orders: it is one the host could not have placed, and it does not end the stream.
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
   * A status keeps the traded fields the stream already has. An unseen order that has traded takes
   * them from its trades, and an order reaching a closed state is read in full. A push for an order
   * the stream has seen close changes nothing.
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
   * The order a closing [status] is of, read in full for its fees and average price, or the status
   * itself when it cannot be read. The push is what says the order closed: a read that still shows
   * it working, as one made a moment too soon can, keeps the state that was pushed.
   */
  private suspend fun closedAs(status: Order): Order {
    val read = read(status.id) ?: return status
    return if (read.state.isClosed()) read else read.copy(state = status.state)
  }

  /**
   * A trade is added to those of its order, by its ID, so one that is pushed again changes nothing.
   * An order first seen through its trade is read in full; one that was open before the stream
   * starts from the trades it had.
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
   * The order as the host reads it by its ID, or null when it cannot be read: the account has no
   * such order, its type is not one this host knows, or the read failed. The stream goes on without
   * it, and the order's next push reads it again.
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

/** The VALR pairs a push names, which are found among VALR's markets before it is merged. */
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

/** A sized order whose trades cover its size is filled, so its final fill reports the state. */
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

/** VALR's own words, which are none when it sends them blank. */
private fun String?.orNull(): String? = this?.takeIf { it.isNotBlank() }
