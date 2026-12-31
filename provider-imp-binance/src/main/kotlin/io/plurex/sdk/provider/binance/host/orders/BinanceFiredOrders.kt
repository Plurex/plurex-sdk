package io.plurex.sdk.provider.binance.host.orders

import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceProduct

/** How many orders of each kind are remembered. The oldest are forgotten first. */
private const val MOST_REMEMBERED = 10_000

/**
 * Remembers which orders in the matching engine were algo orders before their trigger was reached.
 *
 * Such an order does not show this when it is read or listed. The link is given only by the algo
 * order, which names the order it became, and by a report on the user data stream, which names the
 * algo order. The host remembers each link that it sees, so that its listings and its stream can
 * show the order under the ID it was placed with. It also remembers which orders were never algo
 * orders, so that it does not look them up again.
 */
internal class BinanceFiredOrders {
  /**
   * Identifies an order by its number. Each service numbers the orders of each symbol separately.
   */
  private data class Numbered(val product: BinanceProduct, val symbol: String, val number: Long)

  private class Bounded<V> : LinkedHashMap<Numbered, V>() {
    override fun removeEldestEntry(eldest: Map.Entry<Numbered, V>) = size > MOST_REMEMBERED
  }

  private val fired = Bounded<BinanceAlgoOrder>()
  private val ordinary = Bounded<Unit>()

  /** When each algo order was created. A report of a later change does not include this time. */
  private val made = Bounded<Long>()

  /**
   * Remembers which order [algo] became, if it has become one. Returns [algo], with its creation
   * time filled in if the host has ever seen it.
   */
  @Synchronized
  fun learn(product: BinanceProduct, algo: BinanceAlgoOrder): BinanceAlgoOrder {
    val number = Numbered(product, algo.symbol, algo.algoId)
    val known = algo.createTime?.also { made[number] = it } ?: made[number]
    val whole = if (algo.createTime == null) algo.copy(createTime = known) else algo
    algo.becameOrderId?.let { fired[Numbered(product, algo.symbol, it)] = whole }
    return whole
  }

  /** The algo order that became [orderId], or null if the host does not know of one. */
  @Synchronized
  fun of(product: BinanceProduct, symbol: String, orderId: Long): BinanceAlgoOrder? =
      fired[Numbered(product, symbol, orderId)]

  /** Remembers that [orderId] was never an algo order. */
  @Synchronized
  fun learnOrdinary(product: BinanceProduct, symbol: String, orderId: Long) {
    ordinary[Numbered(product, symbol, orderId)] = Unit
  }

  /**
   * Whether the host knows nothing about [orderId]: not that it came from an algo order, and not
   * that it did not.
   */
  @Synchronized
  fun isUnknown(product: BinanceProduct, symbol: String, orderId: Long): Boolean =
      Numbered(product, symbol, orderId).let { it !in fired && it !in ordinary }
}
