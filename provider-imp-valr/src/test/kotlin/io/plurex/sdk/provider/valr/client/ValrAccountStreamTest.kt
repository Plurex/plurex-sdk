package io.plurex.sdk.provider.valr.client

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpRequestBuilder
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.lib.ws.TextSender
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.collected
import java.io.IOException
import java.math.BigDecimal
import java.net.ProtocolException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ValrAccountStreamTest {
  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
  }
  private val credential = Credential.ApiKey(VALR_ID, "key", "secret")
  private val sent = mutableListOf<String>()
  private val sender = TextSender { sent += it }
  private val testObj = ValrAccountStream(json)

  private fun received(text: String) = runBlocking { testObj.received(text, sender) }

  private fun errorOf(text: String) =
      (runCatching { received(text) }.exceptionOrNull() as? ExecutionHostException)?.error

  private inline fun <reified T : ValrAccountSubMessage> pushed(text: String): T =
      (received(text).single() as NativeFeedSignal.Message<ValrAccountSubMessage>).native as T

  @Test
  fun `the connection request carries the key, the time, and the signature of a GET of the path`() {
    val request =
        HttpRequestBuilder().apply { signValrAccountStream(credential, 1_700_000_000_000) }

    // Signed with the secret over the time, GET, /ws/account and no body.
    val signature =
        "81f4917255296532557060acb6ea7adf8885f44f77d8d93b473f748c0dbc9b006f4bc298e5f8dbf6fee8b0" +
            "87081e489b9df31e8432a54ad33962016428c53ad3"
    assertThat(request.headers.entries().associate { it.key to it.value })
        .isEqualTo(
            mapOf(
                "X-VALR-API-KEY" to listOf("key"),
                "X-VALR-SIGNATURE" to listOf(signature),
                "X-VALR-TIMESTAMP" to listOf("1700000000000")))
    assertThat(ValrClient.signRequest("secret", 1_700_000_000_000, "GET", "/ws/account", ""))
        .isEqualTo(signature)
  }

  @Test
  fun `the stream is opened by turning the balance updates off, and nothing is sent to authenticate`() {
    runBlocking { testObj.opened(sender) }

    assertThat(sent)
        .containsExactly("""{"requests":[{"event":"BALANCE_UPDATE"}],"type":"UNSUBSCRIBE"}""")
  }

  @Test
  fun `the feed is live once VALR has authenticated the socket`() {
    val delivered = received("""{"type":"AUTHENTICATED"}""")

    assertThat(delivered).containsExactly(NativeFeedSignal.Live)
    assertThat(sent).isEmpty()
  }

  @Test
  fun `an order's status is delivered with its pair`() {
    val message =
        pushed<ValrAccountSubMessage.OrderStatusUpdate>(
            """{"type":"ORDER_STATUS_UPDATE","currencyPairSymbol":"BTCZAR","data":{
              "orderId":"order-1","orderStatusType":"Failed","currencyPair":"BTCZAR",
              "originalPrice":"80000","remainingQuantity":"0.01","originalQuantity":"0.01",
              "orderSide":"buy","orderType":"post-only limit",
              "failedReason":"Post only cancelled as it would have matched",
              "orderUpdatedAt":"2026-10-30T10:04:36.819Z","orderCreatedAt":"2026-10-30T10:04:36.814Z",
              "customerOrderId":"mine","stopPrice":""}}""")

    assertThat(message.currencyPairSymbol).isEqualTo("BTCZAR")
    assertThat(message.data.orderId).isEqualTo("order-1")
    assertThat(message.data.orderStatusType).isEqualTo(ValrStatusTypes.FAILED)
    assertThat(message.data.orderType).isEqualTo(ValrOrderTypes.LIMIT_POST_ONLY)
    assertThat(message.data.remainingQuantity).isEqualTo(BigDecimal("0.01"))
    assertThat(message.data.failedReason).isEqualTo("Post only cancelled as it would have matched")
    assertThat(message.data.customerOrderId).isEqualTo("mine")
    assertThat(message.data.stopPrice).isNull()
    assertThat(message.data.orderUpdatedAt).isEqualTo("2026-10-30T10:04:36.819Z")
  }

  @Test
  fun `the open orders are delivered, each with what is left of it`() {
    val message =
        pushed<ValrAccountSubMessage.OpenOrdersUpdate>(
            """{"type":"OPEN_ORDERS_UPDATE","data":[{"orderId":"order-1","side":"sell",
              "quantity":"0.1","price":"130000","currencyPair":"BTCZAR",
              "createdAt":"2026-10-30T12:07:32.936Z","originalQuantity":"0.1",
              "remainingQuantity":"0.04","filledPercentage":"60.00","customerOrderId":"",
              "type":"limit","status":"Partially Filled","updatedAt":"2026-10-30T12:07:33.001Z"}]}""")

    val order = message.data.single()
    assertThat(order.orderId).isEqualTo("order-1")
    assertThat(order.currencyPair).isEqualTo("BTCZAR")
    assertThat(order.status).isEqualTo(ValrStatusTypes.PARTIALLY_FILLED)
    assertThat(order.originalQuantity).isEqualTo(BigDecimal("0.1"))
    assertThat(order.remainingQuantity).isEqualTo(BigDecimal("0.04"))
    assertThat(order.updatedAt).isEqualTo("2026-10-30T12:07:33.001Z")
    assertThat(received("""{"type":"OPEN_ORDERS_UPDATE","data":[]}"""))
        .containsExactly(
            NativeFeedSignal.Message(ValrAccountSubMessage.OpenOrdersUpdate(emptyList())))
  }

  @Test
  fun `a trade is delivered with its order, its price and its fee`() {
    val message =
        pushed<ValrAccountSubMessage.NewAccountTrade>(
            """{"type":"NEW_ACCOUNT_TRADE","currencyPairSymbol":"BTCZAR","data":{"price":"9500",
              "quantity":"0.001","currencyPair":"BTCZAR","tradedAt":"2026-10-30T20:36:53.426Z",
              "side":"buy","orderId":"order-1","id":"trade-1","fee":"0.000001",
              "feeCurrency":"BTC"}}""")

    assertThat(message.currencyPairSymbol).isEqualTo("BTCZAR")
    assertThat(message.data.id).isEqualTo("trade-1")
    assertThat(message.data.orderId).isEqualTo("order-1")
    assertThat(message.data.side).isEqualTo("buy")
    assertThat(message.data.price).isEqualTo(BigDecimal("9500"))
    assertThat(message.data.quantity).isEqualTo(BigDecimal("0.001"))
    assertThat(message.data.fee).isEqualTo(BigDecimal("0.000001"))
    assertThat(message.data.feeCurrency).isEqualTo("BTC")
  }

  @Test
  fun `a history record is delivered as the history gives it, its currencies as VALR pushes them`() {
    val record =
        pushed<ValrAccountSubMessage.NewAccountHistoryRecord>(
                """{"type":"NEW_ACCOUNT_HISTORY_RECORD","data":{"id":"12345678",
                  "transactionType":{"type":"LIMIT_BUY","description":"Limit Buy"},
                  "debitCurrency":{"symbol":"R","isActive":true,"shortName":"ZAR"},
                  "debitValue":"1500.00",
                  "creditCurrency":{"symbol":"BTC","isActive":true,"shortName":"BTC"},
                  "creditValue":"0.0015",
                  "feeCurrency":{"symbol":"BTC","isActive":true,"shortName":"BTC"},
                  "feeValue":"0.0000015","eventAt":"2025-01-01T12:00:00.000Z",
                  "additionalInfo":{"currencyPairSymbol":"BTCZAR","orderId":"ord-ws-1"}}}""")
            .data

    assertThat(record.id).isEqualTo("12345678")
    assertThat(record.transactionType)
        .isEqualTo(ValrTransactionTypeInfo(type = "LIMIT_BUY", description = "Limit Buy"))
    assertThat(record.debitCurrency).isEqualTo("ZAR")
    assertThat(record.debitValue).isEqualTo(BigDecimal("1500.00"))
    assertThat(record.creditCurrency).isEqualTo("BTC")
    assertThat(record.feeCurrency).isEqualTo("BTC")
    assertThat(record.feeValue).isEqualTo(BigDecimal("0.0000015"))
    assertThat(record.additionalInfo?.currencyPairSymbol).isEqualTo("BTCZAR")
    assertThat(record.additionalInfo?.orderId).isEqualTo("ord-ws-1")
  }

  @Test
  fun `a pong, an event nothing here reads and a frame of no type deliver nothing and send nothing`() {
    val frames =
        listOf(
            """{"type":"PONG"}""",
            """{"type":"UNSUBSCRIBED"}""",
            """{"type":"BALANCE_UPDATE","data":{"currency":{"shortName":"BTC"}}}""",
            """{"type":"ORDER_PROCESSED","data":{"orderId":"order-1","success":true}}""",
            """{"type":"OPEN_POSITION_UPDATE","data":{}}""",
            """{"type":"AN_EVENT_VALR_ADDS_LATER","data":[]}""",
            """{}""")

    for (frame in frames) assertThat(received(frame), name = frame).isEmpty()
    assertThat(sent).isEmpty()
  }

  @Test
  fun `a frame that cannot be read is an upstream failure`() {
    val frames =
        listOf(
            "not json",
            """["an","array"]""",
            """{"type":"ORDER_STATUS_UPDATE","data":{"orderId":"an order with nothing else"}}""",
            """{"type":"NEW_ACCOUNT_TRADE","data":{"price":"not a number","quantity":"1",
              "currencyPair":"BTCZAR","tradedAt":"2026-10-30T20:36:53.426Z","orderId":"order-1",
              "id":"trade-1","fee":"0","feeCurrency":"BTC"}}""",
            """{"type":"NEW_ACCOUNT_HISTORY_RECORD"}""")

    for (frame in frames) {
      assertThat(errorOf(frame)?.code, name = frame).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    }
  }

  @Test
  fun `an error VALR answers with ends the stream as an upstream failure, with VALR's own words`() {
    val error = errorOf("""{"type":"ERROR","message":"Unknown request"}""")
    val wordless = errorOf("""{"type":"ERROR"}""")

    assertThat(error?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(error?.nativeDescription).isEqualTo("Unknown request")
    assertThat(wordless?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(wordless?.nativeDescription).isNull()
  }

  @Test
  fun `the ping is VALR's own`() {
    assertThat(testObj.ping()).isEqualTo("""{"type":"PING"}""")
  }

  @Test
  fun `a connection request VALR refuses is a rejected credential, or access denied`() {
    // A 401 as the websocket plugin reports it, and any other status as the engine does.
    val unauthorised =
        IllegalStateException("Handshake exception, expected status code 101 but was 401")
    val forbidden = ProtocolException("Expected HTTP 101 response but was '403 Forbidden'")
    val wrapped = IOException("The socket was not opened", unauthorised)
    val unavailable = ProtocolException("Expected HTTP 101 response but was '503 Unavailable'")

    assertThat(testObj.refused(unauthorised)?.error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(testObj.refused(forbidden)?.error?.code).isEqualTo(ErrorCodes.ACCESS_DENIED)
    assertThat(testObj.refused(wrapped)?.error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    // What says nothing of the credential is left to end the stream as unavailable.
    assertThat(testObj.refused(unavailable)).isNull()
    assertThat(testObj.refused(IOException("Connection reset after 401 ms"))).isNull()
  }

  @Test
  fun `a socket VALR closes before it has authenticated it was refused, and after it only closed`() {
    val before = testObj.closed()
    received("""{"type":"AUTHENTICATED"}""")
    val after = testObj.closed()

    assertThat(before?.error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(after).isNull()
  }

  @Test
  fun `a socket that cannot be opened is a stream that ends as unavailable`() {
    // The mock engine has no websockets, so the connection is refused before anything is sent.
    val http = HttpClient(MockEngine { respondOk() }) { install(WebSockets) }

    val (delivered, code) = collected(ValrClient(httpClient = http).subscribeToAccount(credential))

    assertThat(delivered).isEmpty()
    assertThat(code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }
}
