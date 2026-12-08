package io.plurex.sdk.provider.binance.client

import assertk.assertThat
import assertk.assertions.isEqualTo
import io.plurex.sdk.provider.binance.decoded
import org.junit.jupiter.api.Test

class BinanceMarketDataDtosTest {
  @Test
  fun `the exchange information of each product is read`() {
    assertThat(decoded<BinanceExchangeInfo>("spot-exchangeInfo.json").symbols.size).isEqualTo(3)
    assertThat(decoded<BinanceExchangeInfo>("usdm-exchangeInfo.json").symbols.size).isEqualTo(5)
    assertThat(decoded<BinanceExchangeInfo>("coinm-exchangeInfo.json").symbols.size).isEqualTo(3)
    assertThat(decoded<List<BinanceFundingInfo>>("usdm-fundingInfo.json").size).isEqualTo(1)
  }
}
