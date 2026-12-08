package io.plurex.sdk.provider.bybit.client

import assertk.assertThat
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketSizing
import java.math.BigDecimal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

class BybitV5OrderDecodingTest {
  private val json = Json { ignoreUnknownKeys = true }
  private val payload =
      """{
    "orderId":"order-1","symbol":"ETHUSD","createdTime":"1234",
    "orderStatus":"New","qty":"1","side":"Buy","orderType":"Limit",
    "price":"3000","avgPrice":"","cumExecQty":"0","triggerPrice":"",
    "takeProfit":"","stopLoss":""
  }"""

  @Test
  fun `empty optional prices decode without inventing a category`() {
    val order = json.decodeFromString<BybitOrderInternal>(payload)
    assertThat(order.avgPrice).isEqualTo(null)
    assertThat(order.triggerPrice).isEqualTo(null)
    assertThat(order.price).isEqualTo(BigDecimal("3000"))
    val failure = runCatching { order.toBybitV5Order() }.exceptionOrNull()
    assertThat((failure as ExecutionHostException).error.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(order.toBybitV5Order(BybitProductType.inverse).category)
        .isEqualTo(BybitProductType.inverse)
  }

  @Test
  fun `createType survives the copy to the query DTO, and spot simply omits it`() {
    val order =
        json.decodeFromString<BybitOrderInternal>(
            payload.replace("\"orderId\"", "\"createType\":\"CreateByLiq\",\"orderId\""))

    assertThat(order.toBybitV5Order(BybitProductType.linear).createType).isEqualTo("CreateByLiq")
    assertThat(json.decodeFromString<BybitOrderInternal>(payload).createType).isEqualTo(null)
  }

  @Test
  fun `the options an order was placed with survive the copy to the query DTO, and are absent when Bybit sends none`() {
    val placed =
        json
            .decodeFromString<BybitOrderInternal>(
                payload.replace(
                    "\"orderId\"",
                    "\"reduceOnly\":true,\"timeInForce\":\"PostOnly\",\"positionIdx\":2,\"orderId\""))
            .toBybitV5Order(BybitProductType.linear)
    val bare =
        json.decodeFromString<BybitOrderInternal>(payload).toBybitV5Order(BybitProductType.spot)

    assertThat(placed.reduceOnly).isEqualTo(true)
    assertThat(placed.timeInForce).isEqualTo("PostOnly")
    assertThat(placed.positionIdx).isEqualTo(2)
    assertThat(bare.reduceOnly).isEqualTo(null)
    assertThat(bare.timeInForce).isEqualTo(null)
    assertThat(bare.positionIdx).isEqualTo(null)
  }

  @Test
  fun `the time of an order's last change survives the copy to the query DTO, and is absent when Bybit sends none`() {
    val changed =
        json
            .decodeFromString<BybitOrderInternal>(
                payload.replace("\"orderId\"", "\"updatedTime\":\"5678\",\"orderId\""))
            .toBybitV5Order(BybitProductType.linear)
    val bare =
        json.decodeFromString<BybitOrderInternal>(payload).toBybitV5Order(BybitProductType.linear)

    assertThat(changed.updatedTime).isEqualTo("5678")
    assertThat(bare.updatedTime).isEqualTo(null)
  }

  @Test
  fun `an empty liqPrice decodes to none`() {
    val position =
        json.decodeFromString<BybitV5Position>(
            """{
      "positionIdx":0,"riskId":1,"symbol":"BTCUSDT","side":"Buy","size":"1","avgPrice":"50000",
      "positionValue":"50000","leverage":"10","markPrice":"50000","liqPrice":"","bustPrice":"",
      "positionBalance":"5000","takeProfit":"","stopLoss":"","trailingStop":"","createdTime":"1",
      "updatedTime":"2","positionIM":"5000"
    }""")

    assertThat(position.liqPrice).isEqualTo(null)
  }

  @Test
  fun `reduce only uses the documented request field`() {
    val request =
        BybitV5NewOrder(
            category = BybitProductType.linear,
            symbol = "BTCUSDT",
            side = BybitSideV5.Sell,
            orderType = BybitV5OrderType.Market,
            qty = BigDecimal.ONE,
            reduce_only = true)
    val body = json.parseToJsonElement(json.encodeToString(request)).jsonObject
    assertThat(body["reduceOnly"]?.jsonPrimitive?.content).isEqualTo("true")
    assertThat(body.containsKey("reduce_only")).isEqualTo(false)
  }

  @Test
  fun `market sizing follows the reported unit and is null when spot omits it`() {
    val spot = Instrument.Spot("BTC", "USDT")
    val perp = Instrument.Perp("BTC", "USDT")
    val quoteOrder =
        json
            .decodeFromString<BybitOrderInternal>(
                payload.replace("\"qty\":\"1\"", "\"qty\":\"5.28\",\"marketUnit\":\"quoteCoin\""))
            .toBybitV5Order(BybitProductType.spot)
    assertThat(bybitMarketSizing(spot, quoteOrder.qty, quoteOrder.marketUnit))
        .isEqualTo(MarketSizing.Notional(BigDecimal("5.28")))
    assertThat(bybitMarketSizing(spot, BigDecimal.ONE, "baseCoin"))
        .isEqualTo(MarketSizing.Size(BigDecimal.ONE))
    assertThat(bybitMarketSizing(spot, BigDecimal.ONE, null)).isEqualTo(null)
    assertThat(bybitMarketSizing(perp, BigDecimal.ONE, null))
        .isEqualTo(MarketSizing.Size(BigDecimal.ONE))
  }
}
