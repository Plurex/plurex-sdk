package io.plurex.sdk.provider.bybit.venue

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueStreamMessage.Reset
import io.plurex.sdk.execution.venue.VenueStreamMessage.Update
import io.plurex.sdk.provider.bybit.FakeBybitMarketData
import io.plurex.sdk.provider.bybit.withVenueMarkets
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Tests each public stream, frame by frame, with frames like those that Bybit sends. */
class BybitVenueStreamsTest {
  private val now = Instant.parse("2026-12-02T10:00:30Z")
  private val clock =
      object : Clock {
        override fun now() = now
      }
  private val markets = runBlocking {
    BybitVenueMarkets(FakeBybitMarketData().apply { withVenueMarkets() }).load()
  }

  private fun market(name: String): VenueMarket = markets.single { it.instrument.name() == name }

  private val spot = market("BTC-USDT-SPOT")
  private val ethSpot = market("ETH-USDT-SPOT")
  private val perp = market("BTC-USDT-PERP")

  private val sent = mutableListOf<String>()
  private val sender = TextSender { sent += it }

  private fun <T> StreamProtocol<T>.open() = runBlocking { opened(sender) }

  private fun <T> StreamProtocol<T>.receive(text: String): List<T> = runBlocking {
    received(text, sender)
  }

  private fun <T> StreamProtocol<T>.fails(text: String): ExecutionHostException =
      assertThrows<ExecutionHostException> { receive(text) }

  private fun accepted(frame: Int = 0) =
      """{"success":true,"ret_msg":"subscribe","conn_id":"c","req_id":"$frame","op":"subscribe"}"""

  private fun refused(said: String, frame: Int = 0) =
      """{"success":false,"ret_msg":"$said","conn_id":"c","req_id":"$frame","op":"subscribe"}"""

  private fun book(
      topic: String,
      type: String,
      update: Long,
      bids: String,
      asks: String,
      cts: Long = 1_796_205_600_000,
  ) =
      """{"topic":"$topic","ts":${cts + 5},"type":"$type","data":{"s":"BTCUSDT","b":[$bids],""" +
          """"a":[$asks],"u":$update,"seq":900},"cts":$cts}"""

  private fun level(price: String, size: String) =
      OrderBookLevel(BigDecimal(price), BigDecimal(size))

  @Test
  fun `the markets are subscribed to as the stream opens, ten to a numbered frame`() {
    val many = (1..23).map { spot.copy(symbol = "S$it", instrument = spot.instrument) }

    BybitTopStream(many, clock).open()

    assertThat(sent).hasSize(3)
    assertThat(sent[0])
        .isEqualTo(
            """{"op":"subscribe","req_id":"0","args":[""" +
                (1..10).joinToString(",") { """"orderbook.1.S$it"""" } +
                "]}")
    assertThat(sent[2])
        .isEqualTo(
            """{"op":"subscribe","req_id":"2","args":["orderbook.1.S21","orderbook.1.S22",""" +
                """"orderbook.1.S23"]}""")
  }

  @Test
  fun `a stream pings as Bybit asks, and the answer is nothing`() {
    val stream = BybitTopStream(listOf(spot), clock)

    assertThat(stream.ping()).isEqualTo("""{"op":"ping"}""")
    assertThat(
            stream.receive(
                """{"success":true,"ret_msg":"pong","conn_id":"c","req_id":"","op":"ping"}"""))
        .isEmpty()
    assertThat(stream.receive("""{"op":"pong","args":["1796205600000"],"conn_id":"c"}""")).isEmpty()
  }

  @Test
  fun `a book is reset by Bybit's whole book and updated by the levels that changed`() {
    val stream = BybitBookStream(listOf(spot), clock)
    stream.open()
    assertThat(sent.single()).contains(""""args":["orderbook.50.BTCUSDT"]""")
    assertThat(stream.receive(accepted())).isEmpty()

    val reset =
        stream.receive(
            book(
                "orderbook.50.BTCUSDT",
                "snapshot",
                7,
                """["59998","2"],["59999","1"]""",
                """["60002","4"],["60001","3"]"""))
    val update =
        stream.receive(
            book("orderbook.50.BTCUSDT", "delta", 8, """["59999","0"],["59997","5"]""", ""))

    val whole = (reset.single() as Reset).value
    assertThat(reset.single().instrument).isEqualTo(spot.instrument)
    assertThat(whole.bids).containsExactly(level("59999", "1"), level("59998", "2"))
    assertThat(whole.asks).containsExactly(level("60001", "3"), level("60002", "4"))
    // The matching engine's time, and not the time when Bybit sent the push.
    assertThat(whole.observedAt).isEqualTo(Instant.fromEpochMilliseconds(1_796_205_600_000))
    assertThat(whole.receivedAt).isEqualTo(now)
    val changed = (update.single() as Update).value
    assertThat(changed.bids).containsExactly(level("59999", "0"), level("59997", "5"))
    assertThat(changed.asks).isEmpty()
  }

  @Test
  fun `a book Bybit sends whole again is a reset, and is followed from its own number`() {
    val stream = BybitBookStream(listOf(perp), clock)
    stream.receive(
        book("orderbook.50.BTCUSDT", "snapshot", 7, """["59999","1"]""", """["60001","3"]"""))

    val again =
        stream.receive(
            book("orderbook.50.BTCUSDT", "snapshot", 1, """["59990","1"]""", """["60010","3"]"""))
    val update = stream.receive(book("orderbook.50.BTCUSDT", "delta", 2, """["59990","2"]""", ""))

    assertThat(again.single()).isInstanceOf(Reset::class)
    assertThat(update.single()).isInstanceOf(Update::class)
  }

  @Test
  fun `a change to a book that does not follow the last ends the stream as having lost its place`() {
    val stream = BybitBookStream(listOf(spot), clock)
    stream.receive(
        book("orderbook.50.BTCUSDT", "snapshot", 7, """["59999","1"]""", """["60001","3"]"""))
    stream.receive(book("orderbook.50.BTCUSDT", "delta", 8, """["59999","2"]""", ""))

    val gap = stream.fails(book("orderbook.50.BTCUSDT", "delta", 10, """["59999","3"]""", ""))

    assertThat(gap.error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(gap.error.message).contains("BTC-USDT-SPOT")
    assertThat(gap.error.message).contains("update 10")

    val back = BybitBookStream(listOf(spot), clock)
    back.receive(
        book("orderbook.50.BTCUSDT", "snapshot", 7, """["59999","1"]""", """["60001","3"]"""))
    assertThat(
            back
                .fails(book("orderbook.50.BTCUSDT", "delta", 7, """["59999","3"]""", ""))
                .error
                .code)
        .isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a change to a book that came before the book ends the stream`() {
    val stream = BybitBookStream(listOf(spot), clock)

    val lost = stream.fails(book("orderbook.50.BTCUSDT", "delta", 8, """["59999","2"]""", ""))

    assertThat(lost.error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `the best bid and ask are reset by the first book of one level, and updated when it changes`() {
    val stream = BybitTopStream(listOf(spot), clock)
    fun top(bid: String, ask: String, update: Long) =
        book("orderbook.1.BTCUSDT", "snapshot", update, bid, ask)

    val reset = stream.receive(top("""["59999","1"]""", """["60001","3"]""", 1))
    // Bybit repeats the same book every three seconds while nothing changes.
    val same = stream.receive(top("""["59999.0","1.00"]""", """["60001","3"]""", 1))
    val resized = stream.receive(top("""["59999","2"]""", """["60001","3"]""", 2))
    val emptied = stream.receive(top("""["59999","2"]""", "", 3))

    assertThat((reset.single() as Reset).value.bid).isEqualTo(level("59999", "1"))
    assertThat((reset.single() as Reset).value.ask).isEqualTo(level("60001", "3"))
    assertThat(same).isEmpty()
    assertThat((resized.single() as Update).value.bid).isEqualTo(level("59999", "2"))
    assertThat((emptied.single() as Update).value.ask).isNull()
  }

  private fun trade(id: String, at: Long, side: OrderSide = OrderSide.BUY) =
      Trade(id, BigDecimal("60000"), BigDecimal("1"), side, Instant.fromEpochMilliseconds(at), now)

  private fun tradePush(symbol: String, vararg trades: Pair<String, Long>) =
      """{"topic":"publicTrade.$symbol","type":"snapshot","ts":1796205600100,"data":[""" +
          trades.joinToString(",") { (id, at) ->
            """{"T":$at,"s":"$symbol","S":"Sell","v":"0.5","p":"60000.5","L":"PlusTick",""" +
                """"i":"$id","BT":false,"seq":5}"""
          } +
          "]}"

  @Test
  fun `trades are reset by a read once Bybit accepts, and updated by what it pushes after`() {
    val read = mutableListOf<String>()
    val stream =
        BybitTradeStream(listOf(spot, ethSpot), clock) { market ->
          read += market.symbol
          listOf(trade("${market.symbol}-1", 100), trade("${market.symbol}-2", 200))
        }
    stream.open()

    // A trade pushed before the reset is dropped, because the recent trades normally include it.
    val early = stream.receive(tradePush("BTCUSDT", "BTCUSDT-2" to 200))
    val reset = stream.receive(accepted())
    val update =
        stream.receive(
            tradePush("BTCUSDT", "BTCUSDT-4" to 400, "BTCUSDT-2" to 200, "BTCUSDT-3" to 300))
    val known = stream.receive(tradePush("ETHUSDT", "ETHUSDT-1" to 100))

    assertThat(early).isEmpty()
    assertThat(read).containsExactly("BTCUSDT", "ETHUSDT")
    assertThat(reset.map { it.instrument }).containsExactly(spot.instrument, ethSpot.instrument)
    assertThat((reset.first() as Reset).value.map { it.id })
        .containsExactly("BTCUSDT-1", "BTCUSDT-2")
    // The trade that was in the read is not sent again. The other trades are oldest first.
    val pushed = (update.single() as Update).value
    assertThat(pushed.map { it.id }).containsExactly("BTCUSDT-3", "BTCUSDT-4")
    assertThat(pushed.first())
        .isEqualTo(
            Trade(
                "BTCUSDT-3",
                BigDecimal("60000.5"),
                BigDecimal("0.5"),
                OrderSide.SELL,
                Instant.fromEpochMilliseconds(300),
                now))
    assertThat(known).isEmpty()
  }

  private fun ticker(type: String, fields: String, ts: Long = 1_796_205_600_000) =
      """{"topic":"tickers.BTCUSDT","type":"$type","data":{"symbol":"BTCUSDT",$fields},""" +
          """"cs":1,"ts":$ts}"""

  private val wholeTicker =
      """"lastPrice":"60000","markPrice":"60001","indexPrice":"60002","prevPrice24h":"59000",""" +
          """"highPrice24h":"61000","lowPrice24h":"58000","volume24h":"100","turnover24h":"6000000",""" +
          """"openInterest":"1000","fundingRate":"0.0001","nextFundingTime":"1796227200000""""

  @Test
  fun `a price is reset by the whole ticker, and updated only when its own field changes`() {
    val stream =
        BybitTickerStream(listOf(perp), clock) { _, ticker, observedAt, receivedAt ->
          ticker.toPrice(PriceKind.MARK, observedAt, receivedAt)
        }

    val reset = stream.receive(ticker("snapshot", wholeTicker))
    val other = stream.receive(ticker("delta", """"lastPrice":"60005","openInterest":"1001""""))
    val same = stream.receive(ticker("delta", """"markPrice":"60001""""))
    val moved = stream.receive(ticker("delta", """"markPrice":"60003"""", ts = 1_796_205_601_000))

    val first = (reset.single() as Reset).value
    assertThat(first.kind).isEqualTo(PriceKind.MARK)
    assertThat(first.price).isEqualTo(BigDecimal("60001"))
    assertThat(first.observedAt).isEqualTo(Instant.fromEpochMilliseconds(1_796_205_600_000))
    assertThat(first.receivedAt).isEqualTo(now)
    assertThat(other).isEmpty()
    assertThat(same).isEmpty()
    val update = (moved.single() as Update).value
    assertThat(update.price).isEqualTo(BigDecimal("60003"))
    assertThat(update.observedAt).isEqualTo(Instant.fromEpochMilliseconds(1_796_205_601_000))
  }

  @Test
  fun `the fields Bybit sends of a ticker are laid over the ticker held, so every value is whole`() {
    val stream =
        BybitTickerStream(listOf(perp), clock) { market, ticker, observedAt, receivedAt ->
          ticker.toMarketStatistics(market, observedAt, receivedAt)
        }
    stream.receive(ticker("snapshot", wholeTicker))

    val first = stream.receive(ticker("delta", """"volume24h":"101""""))
    val second = stream.receive(ticker("delta", """"highPrice24h":"62000","markPrice":"1""""))
    val unrelated = stream.receive(ticker("delta", """"markPrice":"2","fundingRate":"0.0002""""))

    val statistics = (second.single() as Update).value
    assertThat((first.single() as Update).value.volumeBase).isEqualTo(BigDecimal("101"))
    // The value from the first change is still there, together with the values of the first whole
    // ticker.
    assertThat(statistics.volumeBase).isEqualTo(BigDecimal("101"))
    assertThat(statistics.high).isEqualTo(BigDecimal("62000"))
    assertThat(statistics.open).isEqualTo(BigDecimal("59000"))
    assertThat(statistics.low).isEqualTo(BigDecimal("58000"))
    assertThat(statistics.volumeQuote).isEqualTo(BigDecimal("6000000"))
    assertThat(unrelated).isEmpty()
  }

  @Test
  fun `a spot ticker is whole every time, and a second one is an update where it differs`() {
    val stream =
        BybitTickerStream(listOf(spot), clock) { _, ticker, observedAt, receivedAt ->
          ticker.toPrice(PriceKind.TRADED, observedAt, receivedAt)
        }
    val whole = """"lastPrice":"60000","highPrice24h":"61000","usdIndexPrice":"60000.5""""

    val reset = stream.receive(ticker("snapshot", whole))
    val same = stream.receive(ticker("snapshot", whole))
    val moved = stream.receive(ticker("snapshot", whole.replace("\"60000\"", "\"60010\"")))

    assertThat(reset.single()).isInstanceOf(Reset::class)
    assertThat(same).isEmpty()
    assertThat((moved.single() as Update).value.price).isEqualTo(BigDecimal("60010"))
  }

  @Test
  fun `funding and open interest are read from the same ticker, each on its own stream`() {
    val funding =
        BybitTickerStream(listOf(perp), clock) { _, ticker, observedAt, receivedAt ->
          ticker.toIndicativeFunding(observedAt, receivedAt)
        }
    val interest =
        BybitTickerStream(listOf(perp), clock) { _, ticker, observedAt, receivedAt ->
          ticker.toOpenInterest(observedAt, receivedAt)
        }
    val change = ticker("delta", """"fundingRate":"0.0002"""")

    val fundingReset = funding.receive(ticker("snapshot", wholeTicker))
    interest.receive(ticker("snapshot", wholeTicker))

    assertThat((fundingReset.single() as Reset).value.rate).isEqualTo(BigDecimal("0.0001"))
    assertThat((fundingReset.single() as Reset).value.nextFundingTime)
        .isEqualTo(Instant.fromEpochMilliseconds(1_796_227_200_000))
    assertThat((funding.receive(change).single() as Update).value.rate)
        .isEqualTo(BigDecimal("0.0002"))
    assertThat(interest.receive(change)).isEmpty()
  }

  @Test
  fun `a change to a ticker that came before the ticker ends the stream`() {
    val stream =
        BybitTickerStream(listOf(perp), clock) { _, ticker, observedAt, receivedAt ->
          ticker.toOpenInterest(observedAt, receivedAt)
        }

    val lost = stream.fails(ticker("delta", """"openInterest":"1001""""))

    assertThat(lost.error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(lost.error.message).contains("BTC-USDT-PERP")
  }

  private val minute = 1_796_205_600_000

  private fun candle(start: Long, close: String) =
      Candle(
          Instant.fromEpochMilliseconds(start),
          Instant.fromEpochMilliseconds(start + 60_000),
          BigDecimal("60000"),
          BigDecimal("60010"),
          BigDecimal("59990"),
          BigDecimal(close),
          AssetValue("BTC", BigDecimal("7")),
          AssetValue("USDT", BigDecimal("420000")))

  private fun kline(start: Long, close: String, confirm: Boolean = false) =
      """{"topic":"kline.1.BTCUSDT","data":[{"start":$start,"end":${start + 59_999},""" +
          """"interval":"1","open":"60000","close":"$close","high":"60010","low":"59990",""" +
          """"volume":"7","turnover":"420000","confirm":$confirm,"timestamp":${start + 500}}],""" +
          """"ts":${start + 500},"type":"snapshot"}"""

  @Test
  fun `candles are reset by a read ending with the forming candle, and updated by each push`() {
    val stream =
        BybitKlineStream(listOf(perp), CandleInterval.MINUTE_1) {
          listOf(candle(minute - 60_000, "60000"), candle(minute, "60001"))
        }
    stream.open()
    assertThat(sent.single()).contains(""""args":["kline.1.BTCUSDT"]""")

    val early = stream.receive(kline(minute, "60001"))
    val reset = stream.receive(accepted())
    val same = stream.receive(kline(minute, "60001"))
    val changed = stream.receive(kline(minute, "60002"))
    val closed = stream.receive(kline(minute, "60003", confirm = true))
    val next = stream.receive(kline(minute + 60_000, "60004"))
    val older = stream.receive(kline(minute, "60009"))

    assertThat(early).isEmpty()
    assertThat((reset.single() as Reset).value)
        .containsExactly(candle(minute - 60_000, "60000"), candle(minute, "60001"))
    assertThat(same).isEmpty()
    assertThat((changed.single() as Update).value).containsExactly(candle(minute, "60002"))
    assertThat((closed.single() as Update).value).containsExactly(candle(minute, "60003"))
    assertThat((next.single() as Update).value).containsExactly(candle(minute + 60_000, "60004"))
    assertThat(older).isEmpty()
  }

  @Test
  fun `a market Bybit has no candle of yet is reset by its first push`() {
    val stream = BybitKlineStream(listOf(perp), CandleInterval.MINUTE_1) { emptyList() }

    val accepted = stream.receive(accepted())
    val first = stream.receive(kline(minute, "60001"))
    val second = stream.receive(kline(minute, "60002"))

    assertThat(accepted).isEmpty()
    assertThat((first.single() as Reset).value).containsExactly(candle(minute, "60001"))
    assertThat(second.single()).isInstanceOf(Update::class)
  }

  @Test
  fun `a market Bybit refuses ends the stream, naming it, in spot's words and a contract's`() {
    val onSpot = BybitTopStream(listOf(spot, ethSpot), clock)
    onSpot.open()
    val spotRefusal = onSpot.fails(refused("Invalid symbol :[orderbook.1.ETHUSDT]"))

    val onLinear = BybitBookStream(listOf(market("ETH-USDT-PERP"), perp), clock)
    onLinear.open()
    val linearRefusal =
        onLinear.fails(refused("error:handler not found,topic:orderbook.50.BTCUSDT"))

    assertThat(spotRefusal.error.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(spotRefusal.error.message)
        .isEqualTo("Bybit refused to stream orderbook.1 for ETH-USDT-SPOT")
    assertThat(spotRefusal.error.instruments).isEqualTo(listOf(ethSpot.instrument))
    assertThat(linearRefusal.error.instruments).isEqualTo(listOf(perp.instrument))
    assertThat(spotRefusal.error.nativeDescription)
        .isEqualTo("Invalid symbol :[orderbook.1.ETHUSDT]")
    assertThat(linearRefusal.error.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(linearRefusal.error.message)
        .isEqualTo("Bybit refused to stream orderbook.50 for BTC-USDT-PERP")
  }

  @Test
  fun `a refusal is of the market it names and not of one whose symbol starts the same`() {
    val future = market("BTC-USDT-FUT_20261225")
    val stream = BybitTopStream(listOf(perp, future), clock)
    stream.open()

    val refusal = stream.fails(refused("error:handler not found,topic:orderbook.1.BTCUSDT-25DEC26"))

    assertThat(refusal.error.message)
        .isEqualTo("Bybit refused to stream orderbook.1 for BTC-USDT-FUT_20261225")
  }

  @Test
  fun `a refusal that names no market is Bybit's failure, of the markets its frame asked for`() {
    val many = (1..12).map { spot.copy(symbol = "S$it") } + ethSpot
    val stream = BybitTopStream(many, clock)
    stream.open()

    val refusal = stream.fails(refused("args size >10", frame = 1))

    assertThat(refusal.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(refusal.error.nativeDescription).isEqualTo("args size >10")
    assertThat(refusal.error.message).contains("ETH-USDT-SPOT")
    assertThat(refusal.error.instruments).isEqualTo(many.drop(10).map { it.instrument })
  }

  @Test
  fun `a frame that cannot be read ends the stream as Bybit's failure`() {
    val stream = BybitBookStream(listOf(spot), clock)

    assertThat(stream.fails("not json").error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(
            stream
                .fails("""{"topic":"orderbook.50.BTCUSDT","type":"snapshot","data":{"s":1}}""")
                .error
                .code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(
            stream
                .fails(book("orderbook.50.BTCUSDT", "replay", 1, """["1","1"]""", """["2","1"]"""))
                .error
                .code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    // A topic of a market that this stream did not subscribe to is ignored.
    assertThat(stream.receive(book("orderbook.50.XRPUSDT", "snapshot", 1, "", ""))).isEmpty()
  }

  @Test
  fun `the topics of one stream are held to the characters Bybit takes on one connection`() {
    // The topic "kline.720.<19 characters>" is 32 characters with its quotes and comma.
    val long = spot.copy(symbol = "A".repeat(19))

    requireTopicsFit("kline.720", List(656) { long })
    val refused =
        assertThrows<ExecutionHostException> { requireTopicsFit("kline.720", List(657) { long }) }

    assertThat(refused.error.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(refused.error.issues.single().path).isEqualTo("instruments")
    assertThat(refused.error.message).contains("657 markets")
  }
}
