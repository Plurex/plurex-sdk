package io.plurex.sdk.conformance

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.VenueStreamMessage
import java.math.BigDecimal
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test

class FakeExecutionVenueTest {
  private val spot = FakeExecutionVenue.BTC_SPOT
  private val perp = FakeExecutionVenue.BTC_PERP

  private fun level(price: String, size: String) =
      OrderBookLevel(BigDecimal(price), BigDecimal(size))

  /** Returns the first [count] messages of [stream], and makes [change] once the stream is open. */
  private fun <T> FakeExecutionVenue.following(
      stream: Flow<VenueStreamMessage<T>>,
      count: Int,
      change: FakeExecutionVenue.() -> Unit,
  ): List<VenueStreamMessage<T>> = runBlocking {
    val messages = async { stream.take(count).toList() }
    while (streams() == 0) yield()
    change()
    messages.await()
  }

  private fun codeOf(call: suspend () -> Any?): String? =
      runCatching { runBlocking { call() } }
          .exceptionOrNull()
          .let { (it as? ExecutionHostException)?.error?.code }

  @Test
  fun `a level that is set goes to the book's stream as an update, and to the top's when it is the top`() {
    val venue = FakeExecutionVenue()

    val book =
        venue.following(venue.subscribeToOrderBookL2s(listOf(spot)), count = 3) {
          setLevel(spot, OrderSide.SELL, BigDecimal("60000.03"), BigDecimal("2"))
          setLevel(spot, OrderSide.BUY, BigDecimal("59999.99"), BigDecimal.ZERO)
        }
    val top =
        venue.following(venue.subscribeToOrderBookL1s(listOf(spot)), count = 2) {
          setLevel(spot, OrderSide.SELL, BigDecimal("60000.05"), BigDecimal("3"))
          setLevel(spot, OrderSide.SELL, BigDecimal("60000.01"), BigDecimal("4"))
        }

    assertThat(book[0]).isInstanceOf(VenueStreamMessage.Reset::class)
    assertThat(book[0].value.bids.size).isEqualTo(5)
    assertThat(book[1]).isInstanceOf(VenueStreamMessage.Update::class)
    assertThat(book[1].value.asks).containsExactly(level("60000.03", "2"))
    assertThat(book[1].value.bids).isEmpty()
    assertThat(book[2].value.bids).containsExactly(level("59999.99", "0"))
    // Only the change to the best ask reaches the best bid and ask stream.
    assertThat(top[0].value.bid).isEqualTo(level("59999.98", "0.011"))
    assertThat(top[1]).isInstanceOf(VenueStreamMessage.Update::class)
    assertThat(top[1].value.ask).isEqualTo(level("60000.01", "4"))
    assertThat(venue.streams()).isEqualTo(0)
  }

  @Test
  fun `a level pushed beyond the declared depth is dropped, and the stream is told`() {
    val venue = FakeExecutionVenue()

    val book =
        venue.following(venue.subscribeToOrderBookL2s(listOf(spot)), count = 2) {
          setLevel(spot, OrderSide.BUY, BigDecimal("59999.995"), BigDecimal("1"))
        }
    val read = runBlocking { venue.getOrderBookL2(spot) }

    assertThat(book[1].value.bids).containsExactly(level("59999.995", "1"), level("59999.95", "0"))
    assertThat(read.bids.size).isEqualTo(5)
    assertThat(read.bids.first()).isEqualTo(level("59999.995", "1"))
  }

  @Test
  fun `a book that is replaced goes to its streams as a reset`() {
    val venue = FakeExecutionVenue()
    val bids = listOf(level("59000", "1"))
    val asks = listOf(level("61000", "2"))

    val book =
        venue.following(venue.subscribeToOrderBookL2s(listOf(spot)), count = 2) {
          setBook(spot, bids, asks)
        }

    assertThat(book[1]).isInstanceOf(VenueStreamMessage.Reset::class)
    assertThat(book[1].value.bids).isEqualTo(bids)
    assertThat(book[1].value.asks).isEqualTo(asks)
    assertThat(runBlocking { venue.getOrderBookL1(spot) }.ask).isEqualTo(asks.single())
  }

  @Test
  fun `a trade goes to the streams of trades, of the traded price and of candles`() {
    val venue = FakeExecutionVenue()
    val price = BigDecimal("60000.02")
    fun FakeExecutionVenue.traded() {
      trade(perp, price, BigDecimal("0.5"), OrderSide.SELL)
    }

    val trades = venue.following(venue.subscribeToTrades(listOf(perp)), 2) { traded() }
    val prices =
        venue.following(venue.subscribeToPrices(listOf(perp), PriceKind.TRADED), 2) { traded() }
    val candles =
        venue.following(
            venue.subscribeToCandles(listOf(perp), PriceKind.TRADED, CandleInterval.MINUTE_1), 2) {
              traded()
            }

    assertThat(trades[0].value.size).isEqualTo(FakeExecutionVenue.RECENT_TRADES)
    val trade = trades[1].value.single()
    assertThat(trade.price).isEqualTo(price)
    assertThat(trade.takerSide).isEqualTo(OrderSide.SELL)
    assertThat(trade.id).isNotNull()
    assertThat(prices[1].value.price).isEqualTo(price)
    // The reset ends with the candle now forming, and the update is that candle including the
    // trade.
    assertThat(candles[0].value.size).isEqualTo(FakeExecutionVenue.RESET_CANDLES)
    assertThat(candles[1].value.single().startAt).isEqualTo(candles[0].value.last().startAt)
    assertThat(candles[1].value.single().close).isEqualTo(price)
    assertThat(runBlocking { venue.getPrice(perp, PriceKind.TRADED) }.price).isEqualTo(price)
  }

  @Test
  fun `what a perpetual's venue reports goes to its streams when it is set`() {
    val venue = FakeExecutionVenue()

    val mark =
        venue.following(venue.subscribeToPrices(listOf(perp), PriceKind.MARK), 2) {
          setPrice(perp, PriceKind.MARK, BigDecimal("60010"))
        }
    val funding =
        venue.following(venue.subscribeToIndicativeFundings(listOf(perp)), 2) {
          setIndicativeFunding(perp, BigDecimal("0.0003"))
        }
    val interest =
        venue.following(venue.subscribeToOpenInterests(listOf(perp)), 2) {
          setOpenInterest(perp, BigDecimal("1234"))
        }

    assertThat(mark[1].value.price).isEqualTo(BigDecimal("60010"))
    assertThat(funding[1].value.rate).isEqualTo(BigDecimal("0.0003"))
    assertThat(interest[1].value.amount).isEqualTo(BigDecimal("1234"))
  }

  @Test
  fun `a stream of several markets has only the changes of its own`() {
    val venue = FakeExecutionVenue()
    val eth = FakeExecutionVenue.ETH_PERP

    val trades =
        venue.following(venue.subscribeToTrades(listOf(perp, eth)), 4) {
          trade(spot, BigDecimal("60000"), BigDecimal.ONE)
          trade(eth, BigDecimal("3000"), BigDecimal.ONE)
          trade(perp, BigDecimal("60000"), BigDecimal.ONE)
        }

    assertThat(trades.map { it.instrument }).containsExactly(perp, eth, eth, perp)
    assertThat(venue.reached).containsExactly("SUBSCRIBE_TO_TRADES BTC-USDT-PERP,ETH-USDT-PERP")
  }

  @Test
  fun `a call is checked as a provider checks it, before it reaches the exchange`() {
    val venue = FakeExecutionVenue(credential = FakeExecutionVenue.REQUIRED)
    val account = FakeExecutionVenue.ACCOUNT
    val sol = FakeExecutionVenue.SOL_SPOT
    val every = FakeExecutionVenue.MARKETS.map { it.instrument }

    assertThat(codeOf { venue.getOrderBookL1(spot) }).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(codeOf { venue.getOrderBookL2(sol, account) }).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { venue.getPrice(spot, PriceKind.MARK, account) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { venue.subscribeToOrderBookL2s(listOf(sol), account).take(1).toList() })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { venue.subscribeToTrades(listOf(spot, perp), account).take(1).toList() })
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(codeOf { venue.subscribeToOrderBookL1s(every.take(3), account).take(1).toList() })
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    val unlisted = Instrument.Spot("DOGE", "USDT")
    assertThat(codeOf { venue.subscribeToTrades(listOf(unlisted), account).take(1).toList() })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(codeOf { venue.subscribeToTrades(listOf(spot, unlisted), account).take(1).toList() })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    // The request also has another fault, a market named twice, so the request as a whole is
    // invalid.
    assertThat(
            codeOf {
              venue.subscribeToTrades(listOf(spot, spot, unlisted), account).take(1).toList()
            })
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(venue.reached).isEmpty()
    assertThat(codeOf { venue.getOrderBookL1(sol, account) }).isNull()
    assertThat(venue.reached).containsExactly("GET_ORDER_BOOK_L1 SOL-USDT-SPOT")
  }

  @Test
  fun `a venue that takes no credential ignores one that is sent`() {
    val venue = FakeExecutionVenue()

    assertThat(codeOf { venue.getOrderBookL1(spot, FakeExecutionVenue.ACCOUNT) }).isNull()
    assertThat(venue.venue.credential).isNull()
  }
}
