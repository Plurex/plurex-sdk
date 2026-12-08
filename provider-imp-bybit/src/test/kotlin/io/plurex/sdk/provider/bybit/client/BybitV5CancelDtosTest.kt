package io.plurex.sdk.provider.bybit.client

import assertk.assertThat
import assertk.assertions.isEqualTo
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class BybitV5CancelDtosTest {

  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
  }

  @Test
  fun `deserializes documented batch cancel response`() {
    val raw =
        """
        {
          "retCode": 0,
          "retMsg": "OK",
          "result": {
            "list": [
              {
                "category": "linear",
                "symbol": "BTCUSDT",
                "orderId": "c6f055d9-7f21-4079-913d-e6523a9cfffa",
                "orderLinkId": "linear-004"
              }
            ]
          },
          "retExtInfo": {
            "list": [
              {
                "code": 0,
                "msg": "OK"
              }
            ]
          },
          "time": 1672220042456
        }
        """
            .trimIndent()

    val response = json.decodeFromString<BybitV5Response<BybitV5BatchCancelResponse>>(raw)
    assertThat(response.retCode).isEqualTo(0)
    assertThat(response.retMsg).isEqualTo("OK")

    val result = response.check()
    assertThat(result.list.size).isEqualTo(1)
    val item = result.list.single()
    assertThat(item.category).isEqualTo(BybitProductType.linear)
    assertThat(item.symbol).isEqualTo("BTCUSDT")
    assertThat(item.orderId).isEqualTo("c6f055d9-7f21-4079-913d-e6523a9cfffa")
    assertThat(item.orderLinkId).isEqualTo("linear-004")

    val ext = response.retExtInfo?.list?.single()
    assertThat(ext?.code).isEqualTo(0)
    assertThat(ext?.msg).isEqualTo("OK")
  }

  @Test
  fun `deserializes documented cancel all response`() {
    val raw =
        """
        {
          "retCode": 0,
          "retMsg": "OK",
          "result": {
            "list": [
              {
                "orderId": "order-1",
                "orderLinkId": "link-1"
              }
            ],
            "success": "1"
          },
          "retExtInfo": {
            "list": []
          },
          "time": 1672220042456
        }
        """
            .trimIndent()

    val response = json.decodeFromString<BybitV5Response<BybitV5CancelAllResponse>>(raw)
    assertThat(response.retCode).isEqualTo(0)
    val result = response.check()
    assertThat(result.list?.single()?.orderId).isEqualTo("order-1")
    assertThat(result.success).isEqualTo("1")
  }
}
