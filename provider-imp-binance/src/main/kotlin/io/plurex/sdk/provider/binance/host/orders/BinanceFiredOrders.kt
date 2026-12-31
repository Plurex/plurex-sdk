package io.plurex.sdk.provider.binance.host.orders

import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceProduct

/** How many orders of each kind are remembered, the oldest forgotten first. */
private const val MOST_REMEMBERED = 10_000

/**
 * What the host has learned of which orders in the matching engine were algo orders until their
 * trigger was reached. Nothing on such an order, as it is read or listed, says what it was: the
 * algo order names the order it became, and a report on the user data stream names the algo order.
 * So the host remembers each one it is told of, and gives the order in its listings and its stream
 * under the ID it was placed with. It remembers too the orders it knows were never algo orders, so
 * as not to look them up again.
 */
internal class BinanceFiredOrders {
  /** An order by its number, which each service counts in each symbol. */
  private data class Numbered(val product: BinanceProduct, val symbol: String, val number: Long)

  private class Bounded<V> : LinkedHashMap<Numbered, V>() {
    override fun removeEldestEntry(eldest: Map.Entry<Numbered, V>) = size > MOST_REMEMBERED
  }

  private val fired = Bounded<BinanceAlgoOrder>()
  private val ordinary = Bounded<Unit>()

  /** When each algo order was made, which a report of a change to one does not say. */
  private val made = Bounded<Long>()

  /**
   * Remembers what [algo] became, if it has become an order, and answers with [algo], which has the
   * time it was made where the host has ever been told it.
   */
  @Synchronized
  fun learn(product: BinanceProduct, algo: BinanceAlgoOrder): BinanceAlgoOrder {
    val number = Numbered(product, algo.symbol, algo.algoId)
    val known = algo.createTime?.also { made[number] = it } ?: made[number]
    val whole = if (algo.createTime == null) algo.copy(createTime = known) else algo
    algo.becameOrderId?.let { fired[Numbered(product, algo.symbol, it)] = whole }
    return whole
  }

  /** The algo order that became [orderId], or null when Binance has told the host of none. */
  @Synchronized
  fun of(product: BinanceProduct, symbol: String, orderId: Long): BinanceAlgoOrder? =
      fired[Numbered(product, symbol, orderId)]

  /** Remembers that [orderId] was never an algo order. */
  @Synchronized
  fun learnOrdinary(product: BinanceProduct, symbol: String, orderId: Long) {
    ordinary[Numbered(product, symbol, orderId)] = Unit
  }

  /** Whether nothing is known of [orderId]: neither what it was, nor that it was never another. */
  @Synchronized
  fun isUnknown(product: BinanceProduct, symbol: String, orderId: Long): Boolean =
      Numbered(product, symbol, orderId).let { it !in fired && it !in ordinary }
}
