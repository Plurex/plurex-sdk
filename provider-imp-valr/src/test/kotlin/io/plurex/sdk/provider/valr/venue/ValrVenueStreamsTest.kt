package io.plurex.sdk.provider.valr.venue

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.provider.valr.FakeValrMarketData
import io.plurex.sdk.provider.valr.FakeValrSocket
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.client.ValrMarketDataApi
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import io.plurex.sdk.provider.valr.client.ValrOrderBook
import io.plurex.sdk.provider.valr.client.ValrOrderBookLevel
import io.plurex.sdk.provider.valr.client.ValrTrade
import io.plurex.sdk.provider.valr.client.ValrTradeStreamEvent
import io.plurex.sdk.provider.valr.client.ValrTradeStreamMessage
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.warmVenue
import io.plurex.sdk.provider.valr.withVenueMarkets
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class ValrVenueStreamsTest {
  private val now = Instant.parse("2026-12-02T21:30:30Z")
  private val clock =
      object : Clock {
        override fun now() = now
      }
  private val valr = FakeValrMarketData(clock).withVenueMarkets()
  private val testObj = warmVenue(valr, clock)

  private val btcZar = Instrument.Spot("BTC", "ZAR")
  private val ethZar = Instrument.Spot("ETH", "ZAR")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val key = Credential.ApiKey(VALR_ID, "read-key", "read-secret")

  private fun bd(value: String) = BigDecimal(value)

  /** Sets the messages that a socket sends. It then ends with [end], or as if VALR closed it. */
  private fun script(vararg messages: ValrTradeStreamMessage, end: ExecutionHostException? = null) {
    valr.scripted = {
      flow {
        messages.forEach { emit(it) }
        throw end ?: valrError(ErrorCodes.VENUE_CLOSED_STREAM, "VALR closed the stream")
      }
    }
  }

  /** The messages of a stream before it ended, and the error it ended with. */
  private fun <T> collected(stream: Flow<T>): Pair<List<T>, ExecutionError?> {
    val sent = mutableListOf<T>()
    val ended = runCatching { runBlocking { stream.collect { sent += it } } }.exceptionOrNull()
    return sent to (ended as? ExecutionHostException)?.error
  }

  private fun <T> sent(stream: Flow<T>): List<T> = collected(stream).first

  private fun book(bids: List<Pair<String, String>>, asks: List<Pair<String, String>>, at: String) =
      ValrOrderBook(
          asks = asks.map { (price, size) -> ValrOrderBookLevel(bd(price), bd(size)) },
          bids = bids.map { (price, size) -> ValrOrderBookLevel(bd(price), bd(size)) },
          lastChange = at)

  private val firstBook =
      book(
          bids = listOf("99" to "1", "98" to "2"),
          asks = listOf("101" to "1", "102" to "2"),
          at = "2026-12-02T21:30:01Z")
  private val secondBook =
      book(
          bids = listOf("99" to "3", "97" to "5"),
          asks = listOf("101" to "1", "102" to "2"),
          at = "2026-12-02T21:30:02Z")

  @Test
  fun `a book stream resets with the whole book and then tells only the levels that changed`() {
    script(
        ValrTradeStreamMessage.Subscribed(btcZar),
        ValrTradeStreamMessage.OrderBook(btcZar, firstBook),
        ValrTradeStreamMessage.OrderBook(btcZar, secondBook),
        // The same book again is not a change, so nothing is sent.
        ValrTradeStreamMessage.OrderBook(
            btcZar, secondBook.copy(lastChange = "2026-12-02T21:30:03Z")))

    val (messages, error) = collected(testObj.subscribeToOrderBookL2s(listOf(btcZar)))

    assertThat(messages.size).isEqualTo(2)
    val reset = messages[0]
    assertThat(reset).isInstanceOf(VenueStreamMessage.Reset::class)
    assertThat(reset.instrument).isEqualTo(btcZar)
    assertThat(reset.value.bids)
        .containsExactly(OrderBookLevel(bd("99"), bd("1")), OrderBookLevel(bd("98"), bd("2")))
    assertThat(reset.value.asks)
        .containsExactly(OrderBookLevel(bd("101"), bd("1")), OrderBookLevel(bd("102"), bd("2")))
    assertThat(reset.value.observedAt).isEqualTo(Instant.parse("2026-12-02T21:30:01Z"))
    assertThat(reset.value.receivedAt).isEqualTo(now)

    val update = messages[1]
    assertThat(update).isInstanceOf(VenueStreamMessage.Update::class)
    assertThat(update.value.bids.sortedByDescending { it.price })
        .containsExactly(
            OrderBookLevel(bd("99"), bd("3")),
            OrderBookLevel(bd("98"), bd("0")),
            OrderBookLevel(bd("97"), bd("5")))
    assertThat(update.value.asks).isEmpty()
    assertThat(update.value.observedAt).isEqualTo(Instant.parse("2026-12-02T21:30:02Z"))
    assertThat(error?.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(valr.sockets)
        .containsExactly(
            FakeValrSocket(
                ValrTradeStreamEvent.AGGREGATED_ORDERBOOK_UPDATE, listOf("BTCZAR"), signed = false))
  }

  @Test
  fun `each market of a stream is reset by its own first book`() {
    script(
        ValrTradeStreamMessage.OrderBook(btcZar, firstBook),
        ValrTradeStreamMessage.OrderBook(btcZar, secondBook),
        ValrTradeStreamMessage.OrderBook(ethZar, secondBook))

    val messages = sent(testObj.subscribeToOrderBookL2s(listOf(btcZar, ethZar)))

    assertThat(messages.map { it::class to it.instrument })
        .containsExactly(
            VenueStreamMessage.Reset::class to btcZar,
            VenueStreamMessage.Update::class to btcZar,
            VenueStreamMessage.Reset::class to ethZar)
    assertThat(valr.sockets.single().pairs).containsExactly("BTCZAR", "ETHZAR")
  }

  @Test
  fun `the best bid and ask are followed as the top of a book stream of their own`() {
    script(
        ValrTradeStreamMessage.OrderBook(btcZar, firstBook),
        ValrTradeStreamMessage.OrderBook(btcZar, secondBook))

    val messages = sent(testObj.subscribeToOrderBookL1s(listOf(btcZar)))

    assertThat(messages.map { it::class })
        .containsExactly(VenueStreamMessage.Reset::class, VenueStreamMessage.Update::class)
    assertThat(messages[0].value.bid).isEqualTo(OrderBookLevel(bd("99"), bd("1")))
    assertThat(messages[0].value.ask).isEqualTo(OrderBookLevel(bd("101"), bd("1")))
    assertThat(messages[1].value.bid).isEqualTo(OrderBookLevel(bd("99"), bd("3")))
    assertThat(messages[1].value.ask).isEqualTo(OrderBookLevel(bd("101"), bd("1")))
    assertThat(valr.sockets.single().event)
        .isEqualTo(ValrTradeStreamEvent.AGGREGATED_ORDERBOOK_UPDATE)
  }

  private fun trade(id: String, price: String, at: String, side: String = "buy") =
      ValrTrade(bd(price), bd("0.5"), "BTCZAR", at, side, id)

  @Test
  fun `a trade stream resets with the recent trades once VALR takes the pair, then each new one`() {
    valr.tick()
    valr.tick()
    script(
        // A trade that arrives before the subscription is accepted is in the reset, which is read
        // later.
        ValrTradeStreamMessage.NewTrade(btcZar, trade("early", "60000", "2026-12-02T21:30:29Z")),
        ValrTradeStreamMessage.Subscribed(btcZar),
        // One trade that is in the reset, and one that is older than its newest trade. Neither is
        // sent again.
        ValrTradeStreamMessage.NewTrade(btcZar, trade("BTCZAR-2", "60000", "2026-12-02T21:30:30Z")),
        ValrTradeStreamMessage.NewTrade(btcZar, trade("late", "60000", "2026-12-02T21:30:29Z")),
        ValrTradeStreamMessage.NewTrade(btcZar, trade("new-1", "60001", "2026-12-02T21:30:30Z")),
        ValrTradeStreamMessage.NewTrade(
            btcZar, trade("new-2", "60002", "2026-12-02T21:30:31Z", side = "sell")))

    val messages = sent(testObj.subscribeToTrades(listOf(btcZar)))

    assertThat(messages.map { it::class })
        .containsExactly(
            VenueStreamMessage.Reset::class,
            VenueStreamMessage.Update::class,
            VenueStreamMessage.Update::class)
    assertThat(messages[0].value.map { it.id }).containsExactly("BTCZAR-1", "BTCZAR-2")
    assertThat(messages[1].value.map { it.id }).containsExactly("new-1")
    assertThat(messages[2].value.single().id).isEqualTo("new-2")
    assertThat(messages[2].value.single().price).isEqualTo(bd("60002"))
    assertThat(valr.calls.filter { it.startsWith("recentTrades") })
        .containsExactly("recentTrades BTCZAR public")
  }

  @Test
  fun `a market that has not traded resets with no trades, and its first trade is an update`() {
    val quiet = FakeValrMarketData(clock).withVenueMarkets()
    quiet.scripted = {
      flow {
        emit(ValrTradeStreamMessage.Subscribed(btcZar))
        emit(
            ValrTradeStreamMessage.NewTrade(
                btcZar, trade("first", "60000", "2026-12-02T21:30:29Z")))
      }
    }
    val venue =
        warmVenue(
            object : ValrMarketDataApi by quiet {
              override suspend fun recentTrades(pair: Instrument, credential: Credential.ApiKey?) =
                  emptyList<ValrTrade>()
            },
            clock)

    val messages = runBlocking { venue.subscribeToTrades(listOf(btcZar)).toList() }

    assertThat(messages[0]).isEqualTo(VenueStreamMessage.Reset(btcZar, emptyList()))
    assertThat(messages[1].value.single().id).isEqualTo("first")
  }

  private fun summary(last: String, mark: String, bid: String, volume: String, at: String) =
      ValrMarketSummary(
          currencyPair = "BTCZAR",
          askPrice = bd("101"),
          bidPrice = bd(bid),
          lastTradedPrice = bd(last),
          previousClosePrice = bd("90"),
          baseVolume = bd(volume),
          quoteVolume = bd("1000"),
          highPrice = bd("110"),
          lowPrice = bd("80"),
          created = at,
          markPrice = bd(mark))

  private val summaries =
      arrayOf(
          ValrTradeStreamMessage.Subscribed(btcZar),
          ValrTradeStreamMessage.MarketSummary(
              btcZar, summary("100", "99", "98", "5", "2026-12-02T21:30:01Z")),
          // Only the best bid moved.
          ValrTradeStreamMessage.MarketSummary(
              btcZar, summary("100", "99", "98.5", "5", "2026-12-02T21:30:02Z")),
          // A trade: the last traded price and the volume.
          ValrTradeStreamMessage.MarketSummary(
              btcZar, summary("100.5", "99", "98.5", "6", "2026-12-02T21:30:03Z")),
          // The mark price.
          ValrTradeStreamMessage.MarketSummary(
              btcZar, summary("100.5", "99.5", "98.5", "6", "2026-12-02T21:30:04Z")))

  @Test
  fun `a traded price stream resets with the first summary and updates when the price changes`() {
    script(*summaries)

    val messages = sent(testObj.subscribeToPrices(listOf(btcZar), PriceKind.TRADED))

    assertThat(messages.map { it::class })
        .containsExactly(VenueStreamMessage.Reset::class, VenueStreamMessage.Update::class)
    assertThat(messages.map { it.value.kind }.distinct()).containsExactly(PriceKind.TRADED)
    assertThat(messages.map { it.value.price }).containsExactly(bd("100"), bd("100.5"))
    assertThat(messages.map { it.value.observedAt })
        .containsExactly(
            Instant.parse("2026-12-02T21:30:01Z"), Instant.parse("2026-12-02T21:30:03Z"))
    assertThat(valr.sockets)
        .containsExactly(
            FakeValrSocket(ValrTradeStreamEvent.MARKET_SUMMARY_UPDATE, listOf("BTCZAR"), false))
  }

  @Test
  fun `a mark price stream is its own stream, and updates only when the mark price changes`() {
    script(*summaries)

    val messages = sent(testObj.subscribeToPrices(listOf(btcZar), PriceKind.MARK))

    assertThat(messages.map { it::class })
        .containsExactly(VenueStreamMessage.Reset::class, VenueStreamMessage.Update::class)
    assertThat(messages.map { it.value.kind }.distinct()).containsExactly(PriceKind.MARK)
    assertThat(messages.map { it.value.price }).containsExactly(bd("99"), bd("99.5"))
    assertThat(messages[1].value.observedAt).isEqualTo(Instant.parse("2026-12-02T21:30:04Z"))
  }

  @Test
  fun `a statistics stream updates only when the statistics change`() {
    script(*summaries)

    val messages = sent(testObj.subscribeToMarketStatistics(listOf(btcZar)))

    assertThat(messages.map { it::class })
        .containsExactly(VenueStreamMessage.Reset::class, VenueStreamMessage.Update::class)
    assertThat(messages.map { it.value.volumeBase }).containsExactly(bd("5"), bd("6"))
    assertThat(messages[0].value.high).isEqualTo(bd("110"))
    assertThat(messages[0].value.low).isEqualTo(bd("80"))
    assertThat(messages[0].value.previousClose).isEqualTo(bd("90"))
    assertThat(messages[0].value.open).isNull()
    assertThat(messages[1].value.observedAt).isEqualTo(Instant.parse("2026-12-02T21:30:03Z"))
  }

  @Test
  fun `no price stream is opened for the index price, which VALR does not report`() {
    val (messages, error) = collected(testObj.subscribeToPrices(listOf(btcZar), PriceKind.INDEX))

    assertThat(messages).isEmpty()
    assertThat(error?.code).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(valr.sockets).isEmpty()
  }

  @Test
  fun `a candle stream resets with VALR's candles and makes the forming one from the trades`() {
    // The socket stays open, because an error would arrive before the candles that are still on
    // their way.
    valr.scripted = {
      flow {
        emit(ValrTradeStreamMessage.Subscribed(btcZar))
        emit(ValrTradeStreamMessage.NewTrade(btcZar, trade("t1", "60005", "2026-12-02T21:30:40Z")))
        emit(ValrTradeStreamMessage.NewTrade(btcZar, trade("t2", "59990", "2026-12-02T21:31:05Z")))
        awaitCancellation()
      }
    }
    val messages = runBlocking {
      withTimeout(10.seconds) {
        testObj
            .subscribeToCandles(listOf(btcZar), PriceKind.TRADED, CandleInterval.MINUTE_1)
            .take(3)
            .toList()
      }
    }

    assertThat(messages.map { it::class })
        .containsExactly(
            VenueStreamMessage.Reset::class,
            VenueStreamMessage.Update::class,
            VenueStreamMessage.Update::class)
    val seed = messages[0].value
    assertThat(seed.size).isEqualTo(101)
    assertThat(seed.zipWithNext().all { (a, b) -> a.endAt == b.startAt }).isEqualTo(true)
    assertThat(seed.last().startAt).isEqualTo(Instant.parse("2026-12-02T21:30:00Z"))
    assertThat(seed.last().volume).isEqualTo(AssetValue("BTC", bd("10")))

    // The forming candle is VALR's candle with the new trade added.
    val forming = messages[1].value.single()
    assertThat(forming.startAt).isEqualTo(Instant.parse("2026-12-02T21:30:00Z"))
    assertThat(listOf(forming.open, forming.high, forming.low, forming.close))
        .containsExactly(bd("60000"), bd("60005"), bd("60000"), bd("60005"))
    assertThat(forming.volume).isEqualTo(AssetValue("BTC", bd("10.5")))
    assertThat(forming.turnover).isEqualTo(AssetValue("ZAR", bd("630002.5")))

    // The next candle opens at its first trade, as VALR's candles do.
    val next = messages[2].value.single()
    assertThat(next.startAt).isEqualTo(Instant.parse("2026-12-02T21:31:00Z"))
    assertThat(listOf(next.open, next.high, next.low, next.close))
        .containsExactly(bd("59990"), bd("59990"), bd("59990"), bd("59990"))
    assertThat(next.volume).isEqualTo(AssetValue("BTC", bd("0.5")))

    assertThat(valr.sockets)
        .containsExactly(FakeValrSocket(ValrTradeStreamEvent.NEW_TRADE, listOf("BTCZAR"), false))
    assertThat(valr.calls.filter { it.startsWith("buckets") })
        .containsExactly("buckets BTCZAR 60 newest 100")
  }

  @Test
  fun `candles are followed of the traded price only, in the intervals VALR lists`() {
    val mark =
        collected(
            testObj.subscribeToCandles(listOf(btcZar), PriceKind.MARK, CandleInterval.MINUTE_1))
    val hours =
        collected(
            testObj.subscribeToCandles(listOf(btcZar), PriceKind.TRADED, CandleInterval.HOUR_4))

    assertThat(mark.second?.code).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(hours.second?.code).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(valr.sockets).isEmpty()
  }

  @Test
  fun `a pair VALR refuses ends the stream, naming it, with what the other markets were sent`() {
    valr.refused += "ETHZAR"

    val (messages, error) = collected(testObj.subscribeToOrderBookL2s(listOf(btcZar, ethZar)))

    assertThat(messages.map { it::class to it.instrument })
        .containsExactly(VenueStreamMessage.Reset::class to btcZar)
    assertThat(error?.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(error?.message)
        .isEqualTo("VALR refused to stream AGGREGATED_ORDERBOOK_UPDATE for ETH-ZAR-SPOT")
    assertThat(valr.streams()).isEqualTo(0)
  }

  @Test
  fun `a stream without a key opens an unsigned socket, and ends when VALR closes it`() {
    script(
        ValrTradeStreamMessage.OrderBook(btcZar, firstBook),
        end =
            valrError(
                ErrorCodes.VENUE_CLOSED_STREAM,
                "VALR closed the trade stream, as it does one opened without a key",
                nativeCode = "PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED"))

    val (messages, error) = collected(testObj.subscribeToOrderBookL2s(listOf(btcZar)))

    assertThat(messages.size).isEqualTo(1)
    assertThat(error?.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(error?.nativeCode).isEqualTo("PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED")
    assertThat(valr.sockets.single().signed).isEqualTo(false)
  }

  @Test
  fun `a stream with a key opens a signed socket, and reads its resets with the key`() {
    script(ValrTradeStreamMessage.Subscribed(btcPerp))

    val messages = sent(testObj.subscribeToTrades(listOf(btcPerp), key))

    assertThat(messages.single()).isInstanceOf(VenueStreamMessage.Reset::class)
    assertThat(valr.sockets)
        .containsExactly(
            FakeValrSocket(ValrTradeStreamEvent.NEW_TRADE, listOf("BTCUSDTPERP"), true))
    assertThat(valr.calls.filter { it.startsWith("recentTrades") })
        .containsExactly("recentTrades BTCUSDTPERP with read-key")
  }

  @Test
  fun `a key VALR rejects ends the stream as VALR ended it`() {
    script(end = valrError(ErrorCodes.CREDENTIAL_REJECTED, "VALR closed the trade stream"))

    val (messages, error) = collected(testObj.subscribeToMarketStatistics(listOf(btcZar), key))

    assertThat(messages).isEmpty()
    assertThat(error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
  }

  @Test
  fun `a credential that is not a key of VALR's is refused before a socket is opened`() {
    val other = Credential.ApiKey("bybit", "key", "secret")

    val (_, error) = collected(testObj.subscribeToOrderBookL2s(listOf(btcZar), other))

    assertThat(error?.code).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(valr.sockets).isEmpty()
  }

  @Test
  fun `a stream's markets are checked before a socket is opened, each fault by its path`() {
    val none = collected(testObj.subscribeToTrades(emptyList())).second
    val twice = collected(testObj.subscribeToTrades(listOf(btcZar, btcZar))).second
    val unknown =
        collected(testObj.subscribeToTrades(listOf(btcZar, Instrument.Spot("NO", "PE")))).second
    val inactive =
        collected(testObj.subscribeToTrades(listOf(btcZar, Instrument.Spot("LTC", "BTC")))).second

    assertThat(none?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(twice?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(twice?.issues?.map { it.path }).isEqualTo(listOf("instruments[1]"))
    assertThat(unknown?.code).isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(unknown?.issues?.map { it.path }).isEqualTo(listOf("instruments[1]"))
    // VALR lists the pair, but sends no data for a pair that is not active.
    assertThat(inactive?.code).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(inactive?.issues?.map { it.path }).isEqualTo(listOf("instruments[1]"))
    assertThat(valr.sockets).isEmpty()
  }

  @Test
  fun `no market has a stream of indicative funding or of open interest`() {
    val funding = collected(testObj.subscribeToIndicativeFundings(listOf(btcPerp))).second
    val interest = collected(testObj.subscribeToOpenInterests(listOf(btcPerp))).second

    assertThat(funding?.code).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(interest?.code).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(valr.sockets).isEmpty()
  }

  @Test
  fun `nothing is asked of VALR until a stream is collected`() {
    testObj.subscribeToOrderBookL2s(listOf(btcZar))
    testObj.subscribeToTrades(listOf(btcZar))
    testObj.subscribeToCandles(listOf(btcZar), PriceKind.TRADED, CandleInterval.MINUTE_1)

    assertThat(valr.calls).isEmpty()
    assertThat(valr.sockets).isEmpty()
  }

  @Test
  fun `each collection is a socket of its own, closed when its collector goes`() {
    val stream = testObj.subscribeToOrderBookL2s(listOf(btcZar))

    val first = runBlocking { stream.take(1).toList() }
    val second = runBlocking { stream.take(1).toList() }

    assertThat(first.single()).isInstanceOf(VenueStreamMessage.Reset::class)
    assertThat(second.single()).isInstanceOf(VenueStreamMessage.Reset::class)
    assertThat(valr.sockets.size).isEqualTo(2)
    assertThat(valr.streams()).isEqualTo(0)
    assertThat(first.single().value.observedAt).isNotNull()
    assertThat(now + 1.seconds > first.single().value.receivedAt).isEqualTo(true)
  }
}
