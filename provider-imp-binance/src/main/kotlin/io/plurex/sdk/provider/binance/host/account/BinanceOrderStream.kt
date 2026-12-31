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

/** Binance ends a listen key an hour after it was last kept alive. */
internal val BINANCE_LISTEN_KEY_KEEP_ALIVE = 30.minutes

/**
 * An account's orders on Binance as they change, from the user data stream of each API the host is
 * made for: one connection an API, and the stream is live once each of them is. A report holds the
 * order whole, with what has traded, so a report is the order after it and nothing is added up
 * here.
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

  /** The feeds of the host's APIs as one, which is live once each of them is. */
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
   * Spot's feed. Binance drops the socket of a key it does not take without a word, so the key is
   * shown to the REST API first, with a read that any key that reads an account can make: a key
   * Binance refuses ends the stream with why.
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
   * A futures API's feed, on the listen key Binance gives the account, which is kept alive for as
   * long as the stream is collected. The key is the account's and not this stream's, so it is not
   * closed when the stream is: another stream of the account's is on the same key.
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
 * A pushed order as the host reads the same order, in the market its symbol is listed as, so that
 * the stream's orders and the listings' are one. An order of a symbol the host leaves out, as a
 * dated future is, is left out. A futures push does not say when its order was made: that is what
 * the stream already holds for the order, and for one it first sees, the time of the push, which is
 * then the report that Binance took it.
 *
 * An algo order and the order it became are one order here, told under one ID, so that what it
 * trades is told once. That is the ID it was placed with. The matching engine's reports often come
 * before the algo service says that the trigger was reached, and they name the algo order the order
 * was. What the service says after the engine has closed the order is not told.
 *
 * Where a report names none, a first report of an order that an open algo order could have become
 * is held against the algo order as Binance has it now ([algoOrder]). Where Binance does not say in
 * time, the order is told under the matching engine's ID, and goes on being told under that one
 * alone: when Binance says what it was, the algo order is told as cancelled with nothing traded.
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
  /** The open algo orders that Binance has not said became anything. */
  private val waiting = mutableMapOf<Pair<BinanceProduct, Long>, BinanceAlgoOrder>()

  /** The orders of the matching engine told under their own IDs, by those, the oldest first. */
  private val toldAsItself = LinkedHashSet<String>()

  /** The algo orders that the matching engine's reports have been told as, the oldest first. */
  private val toldAsPlaced = LinkedHashSet<Pair<BinanceProduct, Long>>()

  /** Takes note of an algo order that is open when the stream starts, or that has changed. */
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
    // The matching engine's own reports have closed it already.
    if (held == null && (finished || told)) return emptyList()
    val order =
        if (finished && became != null) {
          val native = orNull { engineOrder(product, algo.symbol, became) }
          algo.toOrder(
              instrument, native, held?.createdAt, traded = message.traded ?: BigDecimal.ZERO)
        } else {
          // What it has traded since its trigger is the matching engine's to tell.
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
   * The algo order that [message] says its order was, or null when it names none. The trigger can
   * be reached before the service has reported the algo order, or can find it, so one that is not
   * found is read again, for a second at most.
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

  /** The algo order that became the order of [message], among those that could have. */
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

  /** [algo] with the time it was placed, which is read where no report has said it. */
  private suspend fun made(product: BinanceProduct, algo: BinanceAlgoOrder): BinanceAlgoOrder =
      if (algo.createTime != null) algo
      else {
        val read = orNull { algoOrder(product, algo.algoId, false) }
        algo.copy(createTime = read?.createTime)
      }

  /** An algo order whose life is told under the ID of the order it became. */
  private fun givenUp(held: Order) =
      MergedOrder(order = held.copy(state = OrderState.CANCELLED), nativeType = "TRIGGERED")

  /** Reports can be behind what was read, and an order that has traded has not traded less. */
  private fun Order.notBehind(held: Order?): Order =
      if (held == null || held.sizeTraded <= sizeTraded) this
      else copy(sizeTraded = held.sizeTraded, averagePrice = held.averagePrice)

  private fun <T> LinkedHashSet<T>.remember(told: T) {
    add(told)
    if (size > MOST_TOLD) remove(first())
  }

  /** A read that a stream can do without: when it fails, the stream goes on with what it has. */
  private suspend fun <T> orNull(read: suspend () -> T?): T? =
      try {
        read()
      } catch (e: ExecutionHostException) {
        null
      }

  private companion object {
    const val MOST_TOLD = 10_000

    /** How often, and how far apart, the algo order that a report names is read. */
    const val NAMED_READS = 6
    val NAMED_PAUSE = 200.milliseconds

    /** How many algo orders are read to find what one order was. */
    const val MOST_READ = 10
  }
}
