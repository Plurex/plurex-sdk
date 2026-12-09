package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.containsExactly
import io.plurex.sdk.provider.binance.client.BinancePrice
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import java.math.BigDecimal
import org.junit.jupiter.api.Test

class BinanceObserveTest {
  @Test
  fun `a spot symbol is a spot market with no settlement, whatever its status`() {
    val markets =
        binanceMarkets(
            BinanceProduct.spot,
            listOf(
                BinanceSymbol(
                    "BTCUSDT", baseAsset = "BTC", quoteAsset = "USDT", status = "TRADING"),
                BinanceSymbol(
                    "LUNAUSDT", baseAsset = "LUNA", quoteAsset = "USDT", status = "BREAK"),
            ),
            listOf(BinancePrice("BTCUSDT", BigDecimal("60000.10000000"))),
        )

    assertThat(markets)
        .containsExactly(
            ObservedMarket(
                "spot",
                "BTCUSDT",
                "BTC",
                "USDT",
                null,
                MarketKind.SPOT,
                "TRADING",
                "60000.10000000"),
            ObservedMarket(
                "spot", "LUNAUSDT", "LUNA", "USDT", null, MarketKind.SPOT, "BREAK", null),
        )
  }

  @Test
  fun `a futures symbol settles in its margin asset, and its kind is read from its contract type`() {
    fun symbol(name: String, contract: String) =
        BinanceSymbol(
            name,
            baseAsset = "1000PEPE",
            quoteAsset = "USDT",
            marginAsset = "USDT",
            contractType = contract,
            status = "TRADING",
        )
    val markets =
        binanceMarkets(
            BinanceProduct.usdm,
            listOf(
                symbol("1000PEPEUSDT", "PERPETUAL"),
                symbol("TSLAUSDT", "TRADIFI_PERPETUAL"),
                symbol("1000PEPEUSDT_270326", "CURRENT_QUARTER"),
                symbol("ODD", ""),
            ),
            listOf(BinancePrice("1000PEPEUSDT", BigDecimal("0.0000123"))),
        )

    assertThat(markets.map { listOf(it.base, it.settlement, it.kind, it.lastPrice) })
        .containsExactly(
            listOf("1000PEPE", "USDT", MarketKind.PERPETUAL, "0.0000123"),
            listOf("1000PEPE", "USDT", MarketKind.PERPETUAL, null),
            listOf("1000PEPE", "USDT", MarketKind.FUTURE, null),
            listOf("1000PEPE", "USDT", MarketKind.OTHER, null),
        )
  }

  @Test
  fun `a COIN-M symbol's status is its contract status`() {
    val markets =
        binanceMarkets(
            BinanceProduct.coinm,
            listOf(
                BinanceSymbol(
                    "BTCUSD_PERP",
                    baseAsset = "BTC",
                    quoteAsset = "USD",
                    marginAsset = "BTC",
                    contractType = "PERPETUAL",
                    contractStatus = "TRADING",
                )),
            listOf(BinancePrice("BTCUSD_PERP", BigDecimal("60000.1"))),
        )

    assertThat(markets)
        .containsExactly(
            ObservedMarket(
                "coinm",
                "BTCUSD_PERP",
                "BTC",
                "USD",
                "BTC",
                MarketKind.PERPETUAL,
                "TRADING",
                "60000.1"))
  }
}
