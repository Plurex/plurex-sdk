// Follow a venue's trades and candles, then keep an order book from its stream.
//
// It runs until it is stopped: it keeps the book for as long as it is left to, and opens the stream
// again when it ends.
//
// Start a gateway that has a venue's plugin first. This example needs no API key, because the venue
// bybit takes none.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.marketdatastreams

// region setup
import io.grpc.ManagedChannelBuilder
import io.grpc.Status
import io.grpc.StatusException
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.venues.v1.Candle
import io.plurex.sdk.execution.venues.v1.CandleInterval
import io.plurex.sdk.execution.venues.v1.OrderBookLevel
import io.plurex.sdk.execution.venues.v1.PriceKind
import io.plurex.sdk.execution.venues.v1.SubscribeToCandlesResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL2sResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToTradesResponse
import io.plurex.sdk.execution.venues.v1.Trade
import io.plurex.sdk.execution.venues.v1.getOrderBookL2Request
import io.plurex.sdk.execution.venues.v1.subscribeToCandlesRequest
import io.plurex.sdk.execution.venues.v1.subscribeToOrderBookL2sRequest
import io.plurex.sdk.execution.venues.v1.subscribeToTradesRequest
import io.plurex.sdk.gateway.client.GatewayClient
import java.math.BigDecimal
import java.util.TreeMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }
  // The examples that follow go here, inside main.
  // endregion

  // The page shows the order book first. It is last here, because it never ends: each of the two
  // streams before it is left after two seconds, by when it has had an update.

  // region trades
  var recent = listOf<Trade>() // the market's recent trades, oldest first
  // endregion

  withTimeoutOrNull(2_000) {
    // region trades
    gateway.venues
        .subscribeToTrades(
            subscribeToTradesRequest {
              venueId = "bybit"
              instruments += btcPerp
            })
        .collect { message ->
          when (message.messageCase) {
            // The recent trades: they replace what was held.
            SubscribeToTradesResponse.MessageCase.RESET -> recent = message.reset.tradesList
            // New trades: add each one not already held.
            SubscribeToTradesResponse.MessageCase.UPDATE -> {
              val held = recent.filter { it.hasId() }.map { it.id }.toSet()
              recent = recent + message.update.tradesList.filter { it.id !in held }
            }
            else -> {} // a kind of message added after your client was built
          }
        }
    // endregion
  }
  val ids = recent.map { it.id }
  check(ids.size > 1 && ids.toSet().size == ids.size)
  println("trades ${recent.size}")

  // region candles
  val candles = mutableListOf<Candle>() // oldest first: the last is the one now forming
  // endregion

  withTimeoutOrNull(2_000) {
    // region candles
    gateway.venues
        .subscribeToCandles(
            subscribeToCandlesRequest {
              venueId = "bybit"
              instruments += btcPerp
              priceKind = PriceKind.PRICE_KIND_TRADED
              // One of the market's supported_subscribe_intervals.
              interval = CandleInterval.CANDLE_INTERVAL_MINUTE_1
            })
        .collect { message ->
          when (message.messageCase) {
            // The recent candles: they replace what was held.
            SubscribeToCandlesResponse.MessageCase.RESET -> {
              candles.clear()
              candles += message.reset.candlesList
            }
            SubscribeToCandlesResponse.MessageCase.UPDATE ->
                for (candle in message.update.candlesList) {
                  if (candles.lastOrNull()?.startAt == candle.startAt) {
                    candles[candles.lastIndex] = candle // the candle now forming, changed
                  } else {
                    candles += candle // the next one: the one before it is complete
                  }
                }
            else -> {} // a kind of message added after your client was built
          }
        }
    // endregion
  }
  val starts = candles.map { it.startAt.seconds }
  check(starts.isNotEmpty() && starts == starts.toSortedSet().toList())
  println("candles ${candles.size}")

  val read =
      gateway.venues
          .getOrderBookL2(
              getOrderBookL2Request {
                venueId = "bybit"
                instrument = btcPerp
              })
          .orderBook
  run {
    val book = read
    // region behind
    val received = book.receivedAt.seconds + book.receivedAt.nanos / 1e9
    val behind = System.currentTimeMillis() / 1e3 - received // seconds, by your clock
    // endregion
    check(Math.abs(behind) < 60)
  }

  // region order-book
  val request = subscribeToOrderBookL2sRequest {
    venueId = "bybit"
    instruments += btcPerp
  }
  // Each side: price -> total size at that price.
  val bids = TreeMap<BigDecimal, BigDecimal>(reverseOrder())
  val asks = TreeMap<BigDecimal, BigDecimal>()

  fun apply(side: TreeMap<BigDecimal, BigDecimal>, levels: List<OrderBookLevel>) {
    for (level in levels) {
      if (BigDecimal(level.size).signum() == 0) {
        side.remove(BigDecimal(level.price))
      } else {
        side[BigDecimal(level.price)] = BigDecimal(level.size)
      }
    }
  }

  // Statuses that opening the stream again does not change.
  val finalStatuses =
      setOf(
          Status.Code.INVALID_ARGUMENT,
          Status.Code.UNIMPLEMENTED,
          Status.Code.UNAUTHENTICATED,
          Status.Code.NOT_FOUND,
      )

  while (true) {
    try {
      gateway.venues.subscribeToOrderBookL2s(request).collect { message ->
        val kind = message.messageCase
        if (kind == SubscribeToOrderBookL2sResponse.MessageCase.RESET) {
          // The whole book: drop what was held.
          bids.clear()
          asks.clear()
        }
        if (kind == SubscribeToOrderBookL2sResponse.MessageCase.RESET ||
            kind == SubscribeToOrderBookL2sResponse.MessageCase.UPDATE) {
          val book =
              if (kind == SubscribeToOrderBookL2sResponse.MessageCase.RESET) message.reset
              else message.update
          apply(bids, book.bidsList)
          apply(asks, book.asksList)
          val bid = bids.firstEntry()?.key
          val ask = asks.firstEntry()?.key
          println("${kind.name.lowercase()} bid $bid ask $ask")
        }
      }
    } catch (ended: StatusException) {
      if (ended.status.code in finalStatuses) throw ended
      delay(1000) // then open another, which starts with a reset
    }
  }
  // endregion
}
