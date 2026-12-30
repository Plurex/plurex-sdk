package io.plurex.sdk.provider.valr.client

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.ktor.client.request.HttpRequestBuilder
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.lib.ws.TextSender
import io.plurex.sdk.provider.valr.VALR_ID
import java.io.IOException
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ValrTradeStreamTest {
  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
  }
  private val btcZar = Instrument.Spot("BTC", "ZAR")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val sent = mutableListOf<String>()
  private val sender = TextSender { sent += it }

  private fun stream(event: ValrTradeStreamEvent, signed: Boolean = false) =
      ValrTradeStream(json, event, listOf(btcZar, btcPerp), signed)

  private val books = stream(ValrTradeStreamEvent.AGGREGATED_ORDERBOOK_UPDATE)

  private fun ValrTradeStream.read(text: String) = runBlocking { received(text, sender) }

  private fun ValrTradeStream.errorOf(text: String) =
      (runCatching { read(text) }.exceptionOrNull() as? ExecutionHostException)?.error

  @Test
  fun `the whole set of pairs is subscribed to in one frame as the socket opens`() {
    runBlocking { books.opened(sender) }

    assertThat(sent)
        .containsExactly(
            """{"subscriptions":[{"event":"AGGREGATED_ORDERBOOK_UPDATE",""" +
                """"pairs":["BTCZAR","BTCUSDTPERP"]}],"type":"SUBSCRIBE"}""")
  }

  @Test
  fun `the connection request of a key is signed as a GET of the trade socket's path`() {
    val request =
        HttpRequestBuilder().apply {
          signValrStream(
              Credential.ApiKey(VALR_ID, "key", "secret"), TRADE_STREAM_PATH, 1_700_000_000_000)
        }

    assertThat(request.headers.entries().associate { it.key to it.value })
        .isEqualTo(
            mapOf(
                "X-VALR-API-KEY" to listOf("key"),
                "X-VALR-SIGNATURE" to
                    listOf(
                        ValrClient.signRequest(
                            "secret", 1_700_000_000_000, "GET", "/ws/trade", "")),
                "X-VALR-TIMESTAMP" to listOf("1700000000000")))
  }

  @Test
  fun `VALR's answer to a pair's subscription says the pair was taken`() {
    assertThat(
            books.read("""{"type":"SUBSCRIBED","message":"AGGREGATED_ORDERBOOK_UPDATE:BTCZAR"}"""))
        .containsExactly(ValrTradeStreamMessage.Subscribed(btcZar))
    // An answer for another event, or a pair that was not asked for, is nothing of this stream's.
    assertThat(books.read("""{"type":"SUBSCRIBED","message":"NEW_TRADE:BTCZAR"}""")).isEmpty()
    assertThat(
            books.read("""{"type":"SUBSCRIBED","message":"AGGREGATED_ORDERBOOK_UPDATE:ETHZAR"}"""))
        .isEmpty()
  }

  @Test
  fun `a book is delivered whole, with when it last changed`() {
    val message =
        books
            .read(
                """{"type":"AGGREGATED_ORDERBOOK_UPDATE","currencyPairSymbol":"BTCZAR","data":{
                "Asks":[{"side":"sell","quantity":"0.02905","price":"1036941",
                  "currencyPair":"BTCZAR","orderCount":1},
                  {"side":"sell","quantity":"0.5","price":"1036950","currencyPair":"BTCZAR",
                  "orderCount":2}],
                "Bids":[{"side":"buy","quantity":"0.1","price":"1036227","currencyPair":"BTCZAR",
                  "orderCount":1}],
                "LastChange":"2026-12-02T21:28:49.896Z","SequenceNumber":50449845}}""")
            .single() as ValrTradeStreamMessage.OrderBook

    assertThat(message.pair).isEqualTo(btcZar)
    assertThat(message.book)
        .isEqualTo(
            ValrOrderBook(
                asks =
                    listOf(
                        ValrOrderBookLevel(BigDecimal("1036941"), BigDecimal("0.02905")),
                        ValrOrderBookLevel(BigDecimal("1036950"), BigDecimal("0.5"))),
                bids = listOf(ValrOrderBookLevel(BigDecimal("1036227"), BigDecimal("0.1"))),
                lastChange = "2026-12-02T21:28:49.896Z",
                sequenceNumber = 50449845))
  }

  @Test
  fun `a trade is delivered with its ID and the side that took`() {
    val message =
        stream(ValrTradeStreamEvent.NEW_TRADE)
            .read(
                """{"type":"NEW_TRADE","currencyPairSymbol":"BTCZAR","data":{"price":"1036227",
                "quantity":"0.00016993","currencyPair":"BTCZAR",
                "tradedAt":"2026-12-02T21:16:07.278Z","takerSide":"sell",
                "id":"01a2389d-5eee-11f0-a2b4-000000000001"}}""")
            .single() as ValrTradeStreamMessage.NewTrade

    assertThat(message.pair).isEqualTo(btcZar)
    assertThat(message.trade)
        .isEqualTo(
            ValrTrade(
                price = BigDecimal("1036227"),
                quantity = BigDecimal("0.00016993"),
                currencyPair = "BTCZAR",
                tradedAt = "2026-12-02T21:16:07.278Z",
                takerSide = "sell",
                id = "01a2389d-5eee-11f0-a2b4-000000000001"))
  }

  @Test
  fun `a market summary is delivered with its prices, its day and when it was made`() {
    val message =
        stream(ValrTradeStreamEvent.MARKET_SUMMARY_UPDATE)
            .read(
                """{"type":"MARKET_SUMMARY_UPDATE","currencyPairSymbol":"BTCUSDTPERP","data":{
                "currencyPairSymbol":"BTCUSDTPERP","askPrice":"59457","bidPrice":"59442",
                "lastTradedPrice":"59758","previousClosePrice":"60800","baseVolume":"1.4664",
                "quoteVolume":"87701.0567","highPrice":"60800","lowPrice":"59275",
                "created":"2026-12-02T21:28:49.896Z","changeFromPrevious":"-1.71",
                "markPrice":"59457"}}""")
            .single() as ValrTradeStreamMessage.MarketSummary

    assertThat(message.pair).isEqualTo(btcPerp)
    assertThat(message.summary.lastTradedPrice).isEqualTo(BigDecimal("59758"))
    assertThat(message.summary.markPrice).isEqualTo(BigDecimal("59457"))
    assertThat(message.summary.previousClosePrice).isEqualTo(BigDecimal("60800"))
    assertThat(message.summary.baseVolume).isEqualTo(BigDecimal("1.4664"))
    assertThat(message.summary.quoteVolume).isEqualTo(BigDecimal("87701.0567"))
    assertThat(message.summary.highPrice).isEqualTo(BigDecimal("60800"))
    assertThat(message.summary.lowPrice).isEqualTo(BigDecimal("59275"))
    assertThat(message.summary.created).isEqualTo("2026-12-02T21:28:49.896Z")
  }

  @Test
  fun `a frame of another event, or of a pair that was not asked for, is passed over`() {
    assertThat(
            books.read(
                """{"type":"NEW_TRADE","currencyPairSymbol":"BTCZAR","data":{"price":"1"}}"""))
        .isEmpty()
    assertThat(
            books.read(
                """{"type":"AGGREGATED_ORDERBOOK_UPDATE","currencyPairSymbol":"ETHZAR",
                "data":{"Asks":[],"Bids":[]}}"""))
        .isEmpty()
    assertThat(books.read("""{"type":"PONG"}""")).isEmpty()
    assertThat(books.read("""{"type":"SOMETHING_NEW","data":{}}""")).isEmpty()
  }

  @Test
  fun `a pair VALR refuses ends the stream as closed by the venue, naming the pair`() {
    val error =
        books.errorOf(
            """{"type":"ERROR","message":"Channel AGGREGATED_ORDERBOOK_UPDATE, pair BTCZAR combination invalid"}""")

    assertThat(error?.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(error?.message)
        .isEqualTo("VALR refused to stream AGGREGATED_ORDERBOOK_UPDATE for BTC-ZAR-SPOT")
    assertThat(error?.instruments).isEqualTo(listOf(Instrument.Spot("BTC", "ZAR")))
    assertThat(error?.nativeDescription)
        .isEqualTo("Channel AGGREGATED_ORDERBOOK_UPDATE, pair BTCZAR combination invalid")
  }

  @Test
  fun `any other error of VALR's ends the stream as a failure of VALR's`() {
    val error = books.errorOf("""{"type":"ERROR","message":"Something went wrong"}""")

    assertThat(error?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(error?.nativeDescription).isEqualTo("Something went wrong")
    // It names no pair, so it may be of any the stream was opened for.
    assertThat(error?.instruments).isEqualTo(listOf(btcZar, btcPerp))
  }

  @Test
  fun `a frame that cannot be read ends the stream as a failure of VALR's`() {
    assertThat(books.errorOf("not json")?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(books.errorOf("[1]")?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(
            books
                .errorOf("""{"type":"AGGREGATED_ORDERBOOK_UPDATE","currencyPairSymbol":"BTCZAR"}""")
                ?.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(
            books
                .errorOf(
                    """{"type":"AGGREGATED_ORDERBOOK_UPDATE","currencyPairSymbol":"BTCZAR",
                    "data":{"Asks":[{"price":"dear","quantity":"1"}],"Bids":[]}}""")
                ?.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `VALR ending a socket opened without a key ends the stream as closed by the venue`() {
    val error = books.errorOf("""{"type":"PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED"}""")

    assertThat(error?.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
    assertThat(error?.nativeCode).isEqualTo("PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED")
  }

  @Test
  fun `VALR limiting the socket ends the stream as rate limited`() {
    assertThat(books.errorOf("""{"type":"RATE_LIMIT_EXCEEDED"}""")?.code)
        .isEqualTo(ErrorCodes.RATE_LIMITED)
  }

  @Test
  fun `the socket is pinged as VALR asks, and VALR's own ping is answered`() {
    assertThat(books.ping()).isEqualTo("""{"type":"PING"}""")

    assertThat(books.read("""{"type":"PING"}""")).isEmpty()
    assertThat(sent).containsExactly("""{"type":"PONG"}""")
  }

  @Test
  fun `a signed socket VALR closes before it has authenticated it was refused its credential`() {
    val signed = stream(ValrTradeStreamEvent.NEW_TRADE, signed = true)

    assertThat(signed.closed()?.error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)

    assertThat(signed.read("""{"type":"AUTHENTICATED"}""")).isEmpty()
    assertThat(signed.closed()).isNull()
  }

  @Test
  fun `a socket opened without a key is not refused a credential when VALR closes it`() {
    assertThat(books.closed()).isNull()
  }

  @Test
  fun `a connection request VALR refuses is the credential's rejection, or access denied`() {
    val rejected =
        books.refused(IOException("Expected HTTP 101 response but was '401 Unauthorized'"))
    val denied = books.refused(IOException("Expected HTTP 101 response but was '403 Forbidden'"))

    assertThat(rejected).isNotNull()
    assertThat(rejected?.error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(denied?.error?.code).isEqualTo(ErrorCodes.ACCESS_DENIED)
    assertThat(books.refused(IOException("Connection reset"))).isNull()
  }
}
