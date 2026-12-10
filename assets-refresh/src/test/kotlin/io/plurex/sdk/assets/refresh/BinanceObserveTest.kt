package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.containsExactly
import io.plurex.sdk.provider.binance.client.BinanceFilter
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
                "60000.10000000",
                null,
                null,
                null),
            ObservedMarket(
                "spot",
                "LUNAUSDT",
                "LUNA",
                "USDT",
                null,
                MarketKind.SPOT,
                "BREAK",
                null,
                null,
                null,
                null),
        )
  }

  @Test
  fun `what a futures symbol is a contract on is kept in Binance's word, and spot says none`() {
    fun symbol(base: String, underlying: String?) =
        BinanceSymbol(
            base + "USDT", baseAsset = base, quoteAsset = "USDT", underlyingType = underlying)

    val futures =
        binanceMarkets(
            BinanceProduct.usdm,
            listOf(symbol("BTC", "COIN"), symbol("TSLA", "EQUITY"), symbol("ODD", "")),
            emptyList(),
        )
    val spot = binanceMarkets(BinanceProduct.spot, listOf(symbol("BTC", null)), emptyList())

    assertThat(futures.map { it.underlying }).containsExactly("COIN", "EQUITY", null)
    assertThat(spot.map { it.underlying }).containsExactly(null)
  }

  @Test
  fun `a symbol's decimals are what Binance accounts in, and the step of a size where that is finer`() {
    val coarse =
        BinanceSymbol(
            "PEPEUSDT",
            baseAsset = "PEPE",
            quoteAsset = "USDT",
            baseAssetPrecision = 2,
            quoteAssetPrecision = 2,
            filters =
                listOf(
                    BinanceFilter("LOT_SIZE", stepSize = BigDecimal("0.00100000")),
                    BinanceFilter("PRICE_FILTER", tickSize = BigDecimal("0.00000001")),
                ))
    val futures =
        BinanceSymbol("BTCUSDT", baseAsset = "BTC", quoteAsset = "USDT", quotePrecision = 8)

    val markets = binanceMarkets(BinanceProduct.spot, listOf(coarse, futures), emptyList())

    assertThat(markets.map { it.baseDecimals to it.quoteDecimals })
        .containsExactly(3 to 2, null to 8)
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
                "60000.1",
                null,
                null,
                null))
  }
}
