package io.plurex.sdk.provider.bybit.client

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.lib.ws.TextSender
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class BybitV5PrivateStreamTest {
  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
  }
  private val credentials = Credential.ApiKey(BYBIT_ID, "key", "secret")
  private val sent = mutableListOf<String>()
  private val sender = TextSender { sent += it }
  private val testObj = BybitV5PrivateStream(credentials, json, nowMillis = { 1_700_000_000_000 })

  private fun received(text: String) = runBlocking { testObj.received(text, sender) }

  private fun errorOf(text: String) =
      (runCatching { received(text) }.exceptionOrNull() as? ExecutionHostException)?.error

  /**
   * An order push from Bybit's documentation, with the fields that do not matter here shortened.
   */
  private val orderPush =
      """{"id":"5923240c6880ab-c59f-420b-9adb-3639adc9dd90","topic":"order","creationTime":1672364262474,
        "data":[{"symbol":"ETHUSDT","orderId":"5cf98598-39a7-459e-97bf-76ca765ee020","side":"Sell",
        "orderType":"Market","cancelType":"UNKNOWN","price":"72.5","qty":"1","orderIv":"",
        "timeInForce":"IOC","orderStatus":"Filled","orderLinkId":"","lastPriceOnCreated":"",
        "reduceOnly":false,"leavesQty":"","leavesValue":"","cumExecQty":"1","cumExecValue":"75",
        "avgPrice":"75","blockTradeId":"","positionIdx":0,"cumExecFee":"0.358635",
        "createdTime":"1672364262444","updatedTime":"1672364262457","rejectReason":"EC_NoError",
        "stopOrderType":"","tpslMode":"","triggerPrice":"","takeProfit":"","stopLoss":"",
        "tpTriggerBy":"","slTriggerBy":"","tpLimitPrice":"","slLimitPrice":"","triggerDirection":0,
        "triggerBy":"","closeOnTrigger":false,"category":"linear","placeType":"","smpType":"None",
        "smpGroup":0,"smpOrderId":"","feeCurrency":"","cumFeeDetail":{"USDT":"0.358635"}}]}"""

  @Test
  fun `the stream is opened with the key, when the signature expires, and the signature`() {
    runBlocking { testObj.opened(sender) }

    // It expires ten seconds from now. The secret signs GET/realtime followed by that time.
    assertThat(sent)
        .containsExactly(
            """{"op":"auth","args":["key",1700000010000,"7ccf9bb4db01ad0e1ee2c3eef8d8b4730fc9bcab069e44972f6723cde7f692f3"]}""")
    assertThat(bybitWsSignature("secret", 1_700_000_010_000))
        .isEqualTo("7ccf9bb4db01ad0e1ee2c3eef8d8b4730fc9bcab069e44972f6723cde7f692f3")
  }

  @Test
  fun `an accepted authentication is answered with the subscription to the order topic`() {
    val delivered =
        received("""{"success":true,"ret_msg":"","op":"auth","conn_id":"cejreaspqfh3sjdnldmg-p"}""")

    assertThat(delivered).isEmpty()
    assertThat(sent).containsExactly("""{"op":"subscribe","args":["order"]}""")
  }

  @Test
  fun `a refused authentication is a rejected credential, with Bybit's own words`() {
    val error =
        errorOf("""{"success":false,"ret_msg":"Invalid API key","op":"auth","conn_id":"c"}""")

    assertThat(error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(error?.nativeDescription).isEqualTo("Invalid API key")
    assertThat(sent).isEmpty()
  }

  @Test
  fun `the feed is live once Bybit acknowledges the subscription, and a refused one is a failure`() {
    val acknowledged =
        received("""{"success":true,"ret_msg":"","op":"subscribe","conn_id":"c","req_id":""}""")
    val refused = errorOf("""{"success":false,"ret_msg":"Not allowed","op":"subscribe"}""")

    assertThat(acknowledged).containsExactly(NativeFeedSignal.Live)
    assertThat(refused?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(sent).isEmpty()
  }

  @Test
  fun `an order push is delivered whole, in its own category`() {
    val message =
        (received(orderPush).single() as NativeFeedSignal.Message<BybitV5AccountSubMessage>).native

    val order = message.data.single()
    assertThat(message.topic).isEqualTo("order")
    assertThat(order.category).isEqualTo(BybitProductType.linear)
    assertThat(order.orderId).isEqualTo("5cf98598-39a7-459e-97bf-76ca765ee020")
    assertThat(order.orderStatus).isEqualTo(BybitV5OrderStatus.Filled)
    assertThat(order.cumExecQty).isEqualTo(BigDecimal("1"))
    assertThat(order.avgPrice).isEqualTo(BigDecimal("75"))
    assertThat(order.cumFeeDetail).isEqualTo(mapOf("USDT" to "0.358635"))
    assertThat(order.triggerPrice).isEqualTo(null)
    assertThat(order.triggerBy).isEqualTo(BybitV5TriggerBy.UNKNOWN)
    assertThat(order.rejectReason).isEqualTo("EC_NoError")
    assertThat(order.timeInForce).isEqualTo("IOC")
    assertThat(order.createdTime).isEqualTo("1672364262444")
    assertThat(order.updatedTime).isEqualTo("1672364262457")
  }

  @Test
  fun `a pong, another topic and an answer to anything else deliver nothing and send nothing`() {
    val frames =
        listOf(
            """{"req_id":"","op":"pong","args":["1675418560633"],"conn_id":"c"}""",
            """{"topic":"wallet","data":[]}""",
            """{"success":true,"ret_msg":"","op":"unsubscribe"}""",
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
            """{"topic":"order","data":[{"orderId":"an order with nothing else"}]}""")

    for (frame in frames) {
      assertThat(errorOf(frame)?.code, name = frame).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    }
  }

  @Test
  fun `the ping is Bybit's own`() {
    assertThat(testObj.ping()).isEqualTo("""{"op":"ping"}""")
  }
}
