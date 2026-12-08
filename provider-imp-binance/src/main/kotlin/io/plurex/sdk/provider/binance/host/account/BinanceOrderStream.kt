package io.plurex.sdk.provider.binance.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.MergedOrder
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderMerger
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.orderStream
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceListenKey
import io.plurex.sdk.provider.binance.client.BinanceOrderStatus
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSend
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import io.plurex.sdk.provider.binance.host.orders.BinanceOrders
import io.plurex.sdk.provider.binance.host.orders.path
import io.plurex.sdk.provider.binance.host.orders.read
import io.plurex.sdk.provider.binance.host.orders.toOrder
import io.plurex.sdk.provider.binance.host.orders.toOrderId
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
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
  fun subscribe(credential: Credential.ApiKey): Flow<OrderStreamMessage> =
      orderStream(
          native = feed(credential),
          openOrders = { orders.openOrders(credential) },
          merger = BinanceOrderMerger(markets),
      )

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
 * the stream's orders and the listings' are one. An order of a symbol the host has no market of, as
 * a dated future is, is not the host's and is left out. A futures push does not say when its order
 * was made: that is what the stream already holds for the order, and for one it first sees, the
 * time of the push, which is then the report that Binance took it.
 */
internal class BinanceOrderMerger(private val markets: BinanceMarkets) :
    OrderMerger<BinanceOrderPush> {
  override suspend fun merge(
      message: BinanceOrderPush,
      cached: (orderId: String) -> Order?,
  ): List<MergedOrder> {
    val native = message.order
    val market = markets.named(message.product, native.symbol) ?: return emptyList()
    val held =
        if (message.product == BinanceProduct.spot) null
        else cached(native.orderId.toOrderId(market.instrument))
    return listOf(
        MergedOrder(
            order = native.toOrder(market, createdAt = held?.createdAt),
            rejection =
                if (native.status == BinanceOrderStatus.REJECTED)
                    OrderChange.Rejected(nativeDescription = message.rejectReason)
                else null,
            nativeType = message.execution))
  }
}
