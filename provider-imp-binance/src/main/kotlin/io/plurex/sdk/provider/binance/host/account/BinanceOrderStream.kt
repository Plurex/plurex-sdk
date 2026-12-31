package io.plurex.sdk.provider.binance.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.MergedOrder
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderMerger
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.orderStream
import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceAlgoStatus
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceListenKey
import io.plurex.sdk.provider.binance.client.BinanceOrder
import io.plurex.sdk.provider.binance.client.BinanceOrderStatus
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSend
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import io.plurex.sdk.provider.binance.host.orders.BinanceFiredOrders
import io.plurex.sdk.provider.binance.host.orders.BinanceOrders
import io.plurex.sdk.provider.binance.host.orders.couldBecome
import io.plurex.sdk.provider.binance.host.orders.path
import io.plurex.sdk.provider.binance.host.orders.read
import io.plurex.sdk.provider.binance.host.orders.toAlgoOrderId
import io.plurex.sdk.provider.binance.host.orders.toOrder
import io.plurex.sdk.provider.binance.host.orders.toOrderId
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * How often a listen key is kept alive. Binance ends a key one hour after it was last kept alive.
 */
internal val BINANCE_LISTEN_KEY_KEEP_ALIVE = 30.minutes

/**
 * Streams the changes to an account's orders on Binance, from the user data stream of each of the
 * host's APIs. There is one connection for each API, and the stream is live once all of them are.
 * Each report contains the whole order, including the total traded, so nothing is added up here.
 */
class BinanceOrderStream(
    private val client: BinanceClientApi,
    private val markets: BinanceMarkets,
    private val orders: BinanceOrders,
    private val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    private val keepAlive: Duration = BINANCE_LISTEN_KEY_KEEP_ALIVE,
) {
  fun subscribe(credential: Credential.ApiKey): Flow<OrderStreamMessage> = flow {
    val merger =
        BinanceOrderMerger(
            markets,
            orders.fired,
            algoOrder = { product, algoId, isFired ->
              orders.settled(credential, product, algoId, isFired)
            },
            engineOrder = { product, symbol, orderId ->
              orders.engineOrder(credential, product, symbol, orderId)
            })
    emitAll(
        orderStream(
            native = feed(credential),
            openOrders = { orders.openOrders(credential, waiting = merger::waitsFor) },
            merger = merger,
        ))
  }

  /** The feeds of all the host's APIs, combined into one. It is live once all of them are. */
  internal fun feed(credential: Credential.ApiKey): Flow<BinanceUserSignal> = channelFlow {
    val followed = BinanceProduct.entries.filter { it in products }
    val live = AtomicInteger(0)
    followed.forEach { product ->
      launch {
        feed(credential, product).collect { signal ->
          when (signal) {
            NativeFeedSignal.Live ->
                if (live.incrementAndGet() == followed.size) send(NativeFeedSignal.Live)
            is NativeFeedSignal.Message -> send(signal)
          }
        }
      }
    }
  }

  private fun feed(
      credential: Credential.ApiKey,
      product: BinanceProduct
  ): Flow<BinanceUserSignal> =
      if (product == BinanceProduct.spot) spotFeed(credential) else futuresFeed(credential, product)

  /**
   * Spot's feed. If Binance does not accept a key, it closes the WebSocket without giving a reason.
   * The key is therefore first tried on the REST API, with a read that is allowed for any key that
   * can read an account. If Binance refuses the key there, the stream ends with that error.
   */
  private fun spotFeed(credential: Credential.ApiKey): Flow<BinanceUserSignal> = flow {
    client.signedGet(
        credential,
        BinanceProduct.spot,
        BinanceProduct.spot.path("account"),
        listOf("omitZeroBalances" to "true"))
    emitAll(client.spotUserStream(BinanceSpotUserStream(credential)))
  }

  /**
   * A futures API's feed, which uses the account's listen key. The key is kept alive while the
   * stream is collected. The key belongs to the account, and other streams of the same account
   * share it, so it is not closed when this stream ends.
   */
  private fun futuresFeed(
      credential: Credential.ApiKey,
      product: BinanceProduct,
  ): Flow<BinanceUserSignal> = channelFlow {
    val path = product.path("listenKey")
    val key =
        client.keyed(BinanceSend.POST, credential, product, path).read<BinanceListenKey>().listenKey
    launch {
      while (true) {
        delay(keepAlive)
        client.keyed(BinanceSend.PUT, credential, product, path)
      }
    }
    client.userStream(product, key, BinanceFuturesUserStream(product)).collect { send(it) }
  }
}

/**
 * Converts pushed orders to the host's orders, so that an order in the stream matches the same
 * order in the listings. An order is left out if the host leaves out its symbol, as with a dated
 * future. A futures push does not say when the order was created. The time comes from the order
 * that the stream already holds, or from the push itself if the order is new to the stream. That
 * push is then normally the report that Binance accepted the order.
 *
 * An algo order and the order that it becomes in the matching engine are reported as one order, so
 * that its trades are reported only once. It keeps the ID that it was placed with. The matching
 * engine's reports often arrive before the algo service says that the trigger was reached, but they
 * contain the ID of the algo order. Anything that the algo service reports after the matching
 * engine has closed the order is ignored.
 *
 * If the first report of an order has no algo order ID, the order may still have come from an open
 * algo order. Any algo order that could match is then read again with [algoOrder]. If Binance does
 * not give the link in time, the order is reported under the matching engine's ID, and keeps that
 * ID from then on. If Binance gives the link later, the algo order is reported as cancelled with
 * nothing traded.
 */
internal class BinanceOrderMerger(
    private val markets: BinanceMarkets,
    private val fired: BinanceFiredOrders = BinanceFiredOrders(),
    private val algoOrder:
        suspend (product: BinanceProduct, algoId: Long, isFired: Boolean) -> BinanceAlgoOrder? =
        { _, _, _ ->
          null
        },
    private val engineOrder:
        suspend (product: BinanceProduct, symbol: String, orderId: Long) -> BinanceOrder? =
        { _, _, _ ->
          null
        },
) : OrderMerger<BinancePush> {
  /**
   * The open algo orders that have not yet become an order in the matching engine, as far as
   * Binance has said.
   */
  private val waiting = mutableMapOf<Pair<BinanceProduct, Long>, BinanceAlgoOrder>()

  /**
   * The IDs of the matching engine orders that were reported under their own IDs, oldest first.
   */
  private val toldAsItself = LinkedHashSet<String>()

  /** The algo orders whose IDs were used to report matching engine orders, oldest first. */
  private val toldAsPlaced = LinkedHashSet<Pair<BinanceProduct, Long>>()

  /** Records an algo order that is open when the stream starts, or that has changed. */
  fun waitsFor(product: BinanceProduct, algo: BinanceAlgoOrder) {
    val key = product to algo.algoId
    val waits =
        algo.becameOrderId == null &&
            (algo.algoStatus == BinanceAlgoStatus.NEW ||
                algo.algoStatus == BinanceAlgoStatus.TRIGGERING)
    if (waits) waiting[key] = algo else waiting -= key
  }

  override suspend fun merge(
      message: BinancePush,
      cached: (orderId: String) -> Order?,
  ): List<MergedOrder> =
      when (message) {
        is BinanceOrderPush -> merge(message, cached)
        is BinanceAlgoPush -> merge(message, cached)
      }

  private suspend fun merge(
      message: BinanceOrderPush,
      cached: (orderId: String) -> Order?,
  ): List<MergedOrder> {
    val native = message.order
    val market = markets.named(message.product, native.symbol) ?: return emptyList()
    val instrument = market.instrument
    fun merged(order: Order) =
        MergedOrder(
            order = order,
            rejection =
                if (native.status == BinanceOrderStatus.REJECTED)
                    OrderChange.Rejected(nativeDescription = message.rejectReason)
                else null,
            nativeType = message.execution)
    if (message.product == BinanceProduct.spot) return listOf(merged(native.toOrder(instrument)))

    val id = native.orderId.toOrderId(instrument)
    val held = cached(id)
    val asItself = held != null || id in toldAsItself
    val was =
        fired.of(message.product, native.symbol, native.orderId)
            ?: if (asItself) null else named(message) ?: firedAs(message)
    if (was != null && !asItself) {
      val placed = cached(was.algoId.toAlgoOrderId(instrument))
      val whole = if (placed == null) made(message.product, was) else was
      val order = whole.toOrder(instrument, native, createdAt = placed?.createdAt)
      toldAsPlaced.remember(message.product to was.algoId)
      return listOf(merged(order.notBehind(placed)))
    }
    toldAsItself.remember(id)
    val order = merged(native.toOrder(instrument, createdAt = held?.createdAt))
    val given = was?.let { cached(it.algoId.toAlgoOrderId(instrument)) }
    return listOfNotNull(order, given?.let { givenUp(it) })
  }

  private suspend fun merge(
      message: BinanceAlgoPush,
      cached: (orderId: String) -> Order?,
  ): List<MergedOrder> {
    val product = message.product
    val algo = fired.learn(product, message.order)
    val told = product to algo.algoId in toldAsPlaced
    if (!told) waitsFor(product, algo)
    val market = markets.named(product, algo.symbol) ?: return emptyList()
    val instrument = market.instrument
    val held = cached(algo.algoId.toAlgoOrderId(instrument))
    val became = algo.becameOrderId
    if (became != null) {
      val id = became.toOrderId(instrument)
      if (id in toldAsItself || cached(id) != null) return listOfNotNull(held?.let { givenUp(it) })
    }
    val finished = algo.algoStatus == BinanceAlgoStatus.FINISHED
    // The matching engine's own reports have already closed it.
    if (held == null && (finished || told)) return emptyList()
    val order =
        if (finished && became != null) {
          val native = orNull { engineOrder(product, algo.symbol, became) }
          algo.toOrder(
              instrument, native, held?.createdAt, traded = message.traded ?: BigDecimal.ZERO)
        } else {
          // Only the matching engine's reports say what it has traded since its trigger.
          val whole = if (held == null) made(product, algo) else algo
          whole.toOrder(instrument, createdAt = held?.createdAt, traded = BigDecimal.ZERO)
        }
    return listOf(
        MergedOrder(
            order = order.notBehind(held),
            rejection =
                if (algo.algoStatus == BinanceAlgoStatus.REJECTED)
                    OrderChange.Rejected(nativeDescription = message.rejectReason)
                else null,
            nativeType = algo.algoStatus))
  }

  /**
   * The algo order that [message] names as the source of its order, or null if it names none. The
   * trigger can be reached before the algo service has reported the algo order, or before a read
   * can find it. If it is not found, it is therefore read again, for up to a second.
   */
  private suspend fun named(message: BinanceOrderPush): BinanceAlgoOrder? {
    val algoId = message.algoId ?: return null
    val key = message.product to algoId
    var algo = waiting[key]
    repeat(NAMED_READS) { read ->
      if (algo == null) {
        if (read > 0) delay(NAMED_PAUSE)
        algo = orNull { algoOrder(message.product, algoId, false) }
      }
    }
    val was = algo?.takeIf { it.symbol == message.order.symbol } ?: return null
    waiting -= key
    return fired.learn(message.product, was.copy(actualOrderId = message.order.orderId.toString()))
  }

  /**
   * Finds the algo order that became the order in [message], among the open algo orders that could
   * match it.
   */
  private suspend fun firedAs(message: BinanceOrderPush): BinanceAlgoOrder? {
    val native = message.order
    if (!fired.isUnknown(message.product, native.symbol, native.orderId)) return null
    return waiting
        .filter { (key, algo) -> key.first == message.product && algo.couldBecome(native) }
        .values
        .sortedByDescending { it.algoStatus == BinanceAlgoStatus.TRIGGERING }
        .take(MOST_READ)
        .firstNotNullOfOrNull { algo ->
          val isFired = algo.algoStatus == BinanceAlgoStatus.TRIGGERING
          orNull { algoOrder(message.product, algo.algoId, isFired) }
              ?.takeIf { it.becameOrderId == native.orderId }
              ?.let { fired.learn(message.product, it) }
        }
  }

  /**
   * Returns [algo] with the time that it was placed. The time is read from Binance if no report has
   * given it.
   */
  private suspend fun made(product: BinanceProduct, algo: BinanceAlgoOrder): BinanceAlgoOrder =
      if (algo.createTime != null) algo
      else {
        val read = orNull { algoOrder(product, algo.algoId, false) }
        algo.copy(createTime = read?.createTime)
      }

  /** Closes an algo order that is now reported under the ID of the order it became. */
  private fun givenUp(held: Order) =
      MergedOrder(order = held.copy(state = OrderState.CANCELLED), nativeType = "TRIGGERED")

  /**
   * Reports can be older than what has already been read. The traded size of an order never goes
   * down, so the larger one is kept.
   */
  private fun Order.notBehind(held: Order?): Order =
      if (held == null || held.sizeTraded <= sizeTraded) this
      else copy(sizeTraded = held.sizeTraded, averagePrice = held.averagePrice)

  private fun <T> LinkedHashSet<T>.remember(told: T) {
    add(told)
    if (size > MOST_TOLD) remove(first())
  }

  /**
   * Runs a read that the stream can do without. If it fails, the stream continues with what it has.
   */
  private suspend fun <T> orNull(read: suspend () -> T?): T? =
      try {
        read()
      } catch (e: ExecutionHostException) {
        null
      }

  private companion object {
    const val MOST_TOLD = 10_000

    /** How many times an algo order named by a report is read, and the pause between reads. */
    const val NAMED_READS = 6
    val NAMED_PAUSE = 200.milliseconds

    /** The most algo orders that are read to find the source of one order. */
    const val MOST_READ = 10
  }
}
