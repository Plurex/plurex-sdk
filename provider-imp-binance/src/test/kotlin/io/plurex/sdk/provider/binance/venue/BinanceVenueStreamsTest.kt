package io.plurex.sdk.provider.binance.venue

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.provider.binance.client.BinanceDepth
import io.plurex.sdk.provider.binance.client.BinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceTop
import io.plurex.sdk.provider.binance.decoded
import io.plurex.sdk.provider.binance.isNumber
import io.plurex.sdk.provider.lib.ws.TextSender
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Tests the messages of Binance's public streams, with frames in the format that its endpoints
 * sent.
 */
class BinanceVenueStreamsTest {
  private val now = Instant.parse("2026-12-03T00:00:00Z")
  private val clock =
      object : Clock {
        override fun now() = now
      }
  private val sent = mutableListOf<String>()
  private val sender = TextSender { sent += it }

  private fun markets(product: BinanceProduct): List<VenueMarket> =
      decoded<BinanceExchangeInfo>("${product.name}-exchangeInfo.json").symbols.mapNotNull {
        it.toVenueMarket(product, null, now)
      }

  private val spot = markets(BinanceProduct.spot).single { it.instrument.name() == "BTC-USDT-SPOT" }
  private val perp = markets(BinanceProduct.usdm).single { it.instrument.name() == "BTC-USDT-PERP" }

  private fun depth(last: Long, bid: String = "100", ask: String = "101") =
      BinanceDepth(
          lastUpdateId = last,
          bids = listOf(listOf(BigDecimal(bid), BigDecimal("1"))),
          asks = listOf(listOf(BigDecimal(ask), BigDecimal("2"))))

  private fun <T> BinancePublicStream<T>.take(text: String) = runBlocking { received(text, sender) }

  private fun errorOf(block: () -> Unit) =
      (runCatching(block).exceptionOrNull() as? ExecutionHostException)?.error

  private val accepted = """{"result":null,"id":1}"""

  @Test
  fun `a stream subscribes as it opens, and a market's reset is read once Binance accepts`() {
    var reads = 0
    val testObj =
        BinanceBookStream(listOf(spot), clock, chained = false) {
          reads++
          depth(10)
        }

    runBlocking { testObj.opened(sender) }
    assertThat(sent)
        .containsExactly("""{"method":"SUBSCRIBE","params":["btcusdt@depth@100ms"],"id":1}""")
    assertThat(reads).isEqualTo(0)

    val reset = testObj.take(accepted).single()

    assertThat(reset).isInstanceOf(VenueStreamMessage.Reset::class)
    assertThat(reset.instrument).isEqualTo(Instrument.Spot("BTC", "USDT"))
    assertThat(reset.value.bids.single().price).isNumber("100")
    assertThat(reset.value.asks.single().size).isNumber("2")
    assertThat(reads).isEqualTo(1)
  }

  @Test
  fun `spot's changes join the book by their numbers, and what the book holds already is left out`() {
    val testObj = BinanceBookStream(listOf(spot), clock, chained = false) { depth(10) }
    runBlocking { testObj.opened(sender) }
    testObj.take(accepted)
    fun change(first: Long, last: Long, bid: String) =
        """{"stream":"btcusdt@depth@100ms","data":{"e":"depthUpdate","E":1,"s":"BTCUSDT","U":$first,"u":$last,"b":[["$bid","3"]],"a":[]}}"""

    // The book already includes this whole event.
    assertThat(testObj.take(change(8, 10, "99"))).isEmpty()
    // This event spans the update that comes next after the book, so it is the first to apply.
    val first = testObj.take(change(9, 12, "99")).single()
    assertThat(first).isInstanceOf(VenueStreamMessage.Update::class)
    assertThat(first.value.bids.single().price).isNumber("99")
    assertThat(first.value.bids.single().size).isNumber("3")
    // The next event starts at the update that follows.
    assertThat(testObj.take(change(13, 14, "98")).size).isEqualTo(1)
  }

  @Test
  fun `a change missed ends the stream as having lost its place`() {
    val testObj = BinanceBookStream(listOf(spot), clock, chained = false) { depth(10) }
    runBlocking { testObj.opened(sender) }
    testObj.take(accepted)
    testObj.take(
        """{"stream":"btcusdt@depth@100ms","data":{"e":"depthUpdate","s":"BTCUSDT","U":11,"u":12,"b":[["99","3"]],"a":[]}}""")

    val error = errorOf {
      testObj.take(
          """{"stream":"btcusdt@depth@100ms","data":{"e":"depthUpdate","s":"BTCUSDT","U":14,"u":15,"b":[["98","3"]],"a":[]}}""")
    }

    assertThat(error?.code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a book read from before the stream's first change is read again`() {
    var reads = 0
    val testObj =
        BinanceBookStream(listOf(perp), clock, chained = true) {
          reads++
          if (reads == 1) depth(10) else depth(30, bid = "102", ask = "103")
        }
    runBlocking { testObj.opened(sender) }
    testObj.take(accepted)

    // The first event starts well after the book that was read.
    val messages =
        testObj.take(
            """{"e":"depthUpdate","E":1,"T":1,"s":"BTCUSDT","U":25,"u":31,"pu":24,"b":[["102","5"]],"a":[]}""")

    assertThat(reads).isEqualTo(2)
    assertThat(messages.first()).isInstanceOf(VenueStreamMessage.Reset::class)
    assertThat(messages.first().value.bids.single().price).isNumber("102")
    assertThat(messages.last()).isInstanceOf(VenueStreamMessage.Update::class)
    // After the first event is applied, each futures event names the last update of the one before
    // it.
    assertThat(
            testObj
                .take(
                    """{"e":"depthUpdate","s":"BTCUSDT","U":32,"u":35,"pu":31,"b":[["101","1"]],"a":[]}""")
                .size)
        .isEqualTo(1)
    assertThat(
            errorOf {
                  testObj.take(
                      """{"e":"depthUpdate","s":"BTCUSDT","U":40,"u":41,"pu":39,"b":[],"a":[]}""")
                }
                ?.code)
        .isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `the best bid and ask follow the top of the partial book, and a push that changes neither is none`() {
    val top =
        BinanceTop(
            bid = BigDecimal("100") to BigDecimal("1"),
            ask = BigDecimal("101") to BigDecimal("2"),
            updateId = 10,
            time = null)
    val testObj = BinanceTopStream(listOf(spot), clock) { top }
    runBlocking { testObj.opened(sender) }
    assertThat(sent.single())
        .isEqualTo("""{"method":"SUBSCRIBE","params":["btcusdt@depth5@100ms"],"id":1}""")
    val reset = testObj.take(accepted).single()
    assertThat(reset).isInstanceOf(VenueStreamMessage.Reset::class)
    fun push(id: Long, bid: String, size: String) =
        """{"stream":"btcusdt@depth5@100ms","data":{"lastUpdateId":$id,"bids":[["$bid","$size"],["90","9"]],"asks":[["101","2"],["102","1"]]}}"""

    // The first push is not newer than what was read. The second changes only a deeper level. The
    // third changes the best bid or ask.
    assertThat(testObj.take(push(10, "100.5", "1"))).isEmpty()
    assertThat(testObj.take(push(11, "100", "1"))).isEmpty()
    val update: VenueStreamMessage<OrderBookL1> = testObj.take(push(12, "100", "4")).single()
    assertThat(update).isInstanceOf(VenueStreamMessage.Update::class)
    assertThat(update.value.bid?.size).isNumber("4")
    assertThat(update.value.ask?.price).isNumber("101")
  }

  @Test
  fun `a futures partial book is shaped as a change, and names its symbol`() {
    val top = BinanceTop(bid = null, ask = null, updateId = 5, time = null)
    val testObj = BinanceTopStream(listOf(perp), clock) { top }
    runBlocking { testObj.opened(sender) }
    testObj.take(accepted)

    val update =
        testObj
            .take(
                """{"e":"depthUpdate","E":1796290229391,"T":1796290229390,"s":"BTCUSDT","ps":"BTCUSDT","U":7,"u":9,"pu":6,"b":[["55322.80","5.795"]],"a":[["55322.90","3.150"]]}""")
            .single()

    assertThat(update.value.bid?.price).isNumber("55322.8")
    assertThat(update.value.observedAt).isEqualTo(Instant.fromEpochMilliseconds(1796290229390))
  }

  @Test
  fun `markets are subscribed to a frame at a time, each once the one before is answered`() {
    val many =
        (1..12).map { spot.copy(symbol = "S$it", instrument = Instrument.Spot("S$it", "USDT")) }
    val testObj = BinanceBookStream(many, clock, chained = false) { depth(1) }

    runBlocking { testObj.opened(sender) }
    assertThat(sent.size).isEqualTo(1)
    val first = testObj.take(accepted)
    assertThat(first.size).isEqualTo(BINANCE_MARKETS_PER_FRAME)
    assertThat(sent.size).isEqualTo(2)
    assertThat(sent.last())
        .isEqualTo(
            """{"method":"SUBSCRIBE","params":["s11@depth@100ms","s12@depth@100ms"],"id":2}""")
    assertThat(testObj.take("""{"result":null,"id":2}""").size).isEqualTo(2)
    // The answer to a ping shows only that the connection is alive.
    assertThat(testObj.ping()).isEqualTo("""{"method":"LIST_SUBSCRIPTIONS","id":0}""")
    assertThat(testObj.take("""{"result":["s1@depth@100ms"],"id":0}""")).isEmpty()
  }

  @Test
  fun `a subscription Binance refuses ends the stream, and its restart is said when it closes`() {
    val testObj = BinanceBookStream(listOf(spot), clock, chained = false) { depth(1) }
    runBlocking { testObj.opened(sender) }

    val refused = errorOf {
      testObj.take("""{"error":{"code":2,"msg":"Invalid request"},"id":1}""")
    }
    assertThat(refused?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(refused?.nativeDescription).isEqualTo("Invalid request")
    assertThat(refused?.instruments).isEqualTo(listOf(spot.instrument))

    assertThat(testObj.closed()).isNull()
    assertThat(testObj.take("""{"e":"serverShutdown","E":1}""")).isEmpty()
    assertThat(testObj.closed()?.error?.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(errorOf { testObj.take("[]") }?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `a book that Binance recorded is read as it is`() {
    val book: OrderBookL2 = decoded<BinanceDepth>("live-f-depth.json").toOrderBookL2(now)
    assertThat(book.bids.first().price).isNumber("56157.7")
    assertThat(book.asks.first().size).isNumber("9.625")
    assertThat(book.observedAt).isEqualTo(Instant.fromEpochMilliseconds(1796287449846))
    assertThat(decoded<BinanceDepth>("live-spot-depth.json").toOrderBookL2(now).observedAt).isNull()
  }
}
