package io.plurex.sdk.provider.binance.host.orders

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceProduct
import org.junit.jupiter.api.Test

/** Tests what the host remembers about the algo orders that became orders. */
class BinanceFiredOrdersTest {
  private val testObj = BinanceFiredOrders()

  private fun algo(made: Long?, became: String? = null) =
      BinanceAlgoOrder(
          algoId = 5,
          orderType = "STOP",
          symbol = "BTCUSDT",
          side = "BUY",
          algoStatus = if (became == null) "NEW" else "TRIGGERED",
          createTime = made,
          actualOrderId = became)

  @Test
  fun `a report that does not say when the order was made does not lose the time`() {
    testObj.learn(BinanceProduct.usdm, algo(made = 100))
    testObj.learn(BinanceProduct.usdm, algo(made = null, became = "77"))

    assertThat(testObj.of(BinanceProduct.usdm, "BTCUSDT", 77)?.createTime).isEqualTo(100L)
    // Each API has its own order numbers.
    assertThat(testObj.of(BinanceProduct.coinm, "BTCUSDT", 77)).isNull()
  }
}
