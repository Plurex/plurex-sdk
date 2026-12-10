package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.containsExactly
import io.plurex.sdk.provider.valr.client.ValrCurrencyPair
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import java.math.BigDecimal
import org.junit.jupiter.api.Test

class ValrObserveTest {
  private fun pair(symbol: String, base: String, quote: String, type: String, active: Boolean) =
      ValrCurrencyPair(
          symbol = symbol,
          baseCurrency = base,
          quoteCurrency = quote,
          active = active,
          minBaseAmount = BigDecimal.ONE,
          maxBaseAmount = BigDecimal.TEN,
          minQuoteAmount = BigDecimal.ONE,
          maxQuoteAmount = BigDecimal.TEN,
          tickSize = BigDecimal.ONE,
          baseDecimalPlaces = 8,
          currencyPairType = type,
          marginTradingAllowed = false,
      )

  @Test
  fun `a pair is a market of its type, with the last traded price of its summary`() {
    val markets =
        valrMarkets(
            listOf(
                pair("BTCZAR", "BTC", "ZAR", "SPOT", active = true),
                pair("BTCUSDTPERP", "BTC", "USDT", "FUTURE", active = true),
                pair("R1ZAR", "R1", "ZAR", "SPOT", active = false),
                pair("ODD", "A", "B", "BASKET", active = true),
            ),
            listOf(
                ValrMarketSummary("BTCZAR", lastTradedPrice = BigDecimal("1100000")),
                ValrMarketSummary("BTCUSDTPERP", lastTradedPrice = BigDecimal("60000.5")),
                ValrMarketSummary("R1ZAR"),
            ),
        )

    assertThat(markets)
        .containsExactly(
            ObservedMarket(
                "spot",
                "BTCZAR",
                "BTC",
                "ZAR",
                null,
                MarketKind.SPOT,
                "active",
                "1100000",
                null,
                8,
                null),
            ObservedMarket(
                "future",
                "BTCUSDTPERP",
                "BTC",
                "USDT",
                null,
                MarketKind.PERPETUAL,
                "active",
                "60000.5",
                null,
                8,
                null),
            ObservedMarket(
                "spot",
                "R1ZAR",
                "R1",
                "ZAR",
                null,
                MarketKind.SPOT,
                "inactive",
                null,
                null,
                8,
                null),
            ObservedMarket(
                "basket", "ODD", "A", "B", null, MarketKind.OTHER, "active", null, null, 8, null),
        )
  }
}
