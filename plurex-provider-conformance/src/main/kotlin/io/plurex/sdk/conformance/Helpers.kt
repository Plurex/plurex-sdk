package io.plurex.sdk.conformance

import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.Page
import java.math.BigDecimal
import java.math.RoundingMode

/** The most pages a listing is followed for before it is taken never to end. */
private const val MOST_PAGES = 1_000

/** Every item of a paged listing, following the cursor to its end. */
suspend fun <T> ExecutionHost.listEvery(page: suspend (cursor: String?) -> Page<T>): List<T> {
  val items = mutableListOf<T>()
  var cursor: String? = null
  repeat(MOST_PAGES) {
    val next = page(cursor)
    items += next.items
    cursor = next.nextCursor ?: return items
  }
  fail("A listing on ${host.id} gave a cursor for $MOST_PAGES pages and no end")
}

internal fun BigDecimal.roundTo(increment: BigDecimal, mode: RoundingMode): BigDecimal =
    divide(increment, 0, mode).multiply(increment)

/**
 * A limit price that rests: a fifth away from the top of book, on the side that does not trade, and
 * on the market's price increment.
 */
internal suspend fun CheckContext.restingLimitPrice(market: Market, side: OrderSide): BigDecimal {
  val book = topOfBook.topOfBook(market.instrument)
  val increment = market.orderTypes.limit.price.increment
  val price =
      when (side) {
        OrderSide.BUY ->
            (book.bid ?: book.ask)
                ?.multiply(BigDecimal("0.8"))
                ?.roundTo(increment, RoundingMode.DOWN)
        OrderSide.SELL ->
            (book.ask ?: book.bid)?.multiply(BigDecimal("1.2"))?.roundTo(increment, RoundingMode.UP)
      } ?: skip("The top of book for ${market.instrument} has no price")
  ensure(price.signum() > 0) {
    "The top of book for ${market.instrument} gives no price above zero"
  }
  return price
}

/**
 * The smallest size a limit order at [price] may have: the market's least size, and enough to reach
 * its least value, on its size increment. The value is taken as price times size times the contract
 * size, which holds for spot and linear contracts.
 */
internal fun Market.smallestLimitSize(price: BigDecimal): BigDecimal {
  val spec = orderTypes.limit
  val increment = spec.size.increment
  val leastSize = spec.size.min ?: increment
  val forValue =
      spec.value.min?.divide(price.multiply(contractDetails.contractSize), 18, RoundingMode.UP)
          ?: BigDecimal.ZERO
  return leastSize.max(forValue).roundTo(increment, RoundingMode.UP).max(increment)
}
