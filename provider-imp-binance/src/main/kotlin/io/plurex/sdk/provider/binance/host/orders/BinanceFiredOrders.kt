package io.plurex.sdk.provider.binance.host.orders

import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceProduct

/** How many orders are remembered, the oldest forgotten first. */
private const val MOST_REMEMBERED = 10_000

/**
 * The orders in the matching engine that were algo orders until their trigger was reached, as far
 * as Binance has told the host. Nothing on such an order says what it was: only the algo order
 * names the order it became. So the host remembers each one it is told of, and gives the order in
 * its listings and its stream under the ID it was placed with.
 */
internal class BinanceFiredOrders {
  private data class Placed(val product: BinanceProduct, val symbol: String, val orderId: Long)

  private val remembered =
      object : LinkedHashMap<Placed, BinanceAlgoOrder>() {
        override fun removeEldestEntry(eldest: Map.Entry<Placed, BinanceAlgoOrder>) =
            size > MOST_REMEMBERED
      }

  /** Remembers what [algo] became, if it has become an order. */
  @Synchronized
  fun learn(product: BinanceProduct, algo: BinanceAlgoOrder) {
    val became = algo.becameOrderId ?: return
    remembered[Placed(product, algo.symbol, became)] = algo
  }

  /** The algo order that became [orderId], or null when Binance has told the host of none. */
  @Synchronized
  fun of(product: BinanceProduct, symbol: String, orderId: Long): BinanceAlgoOrder? =
      remembered[Placed(product, symbol, orderId)]
}
