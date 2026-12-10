package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitInstrument
import io.plurex.sdk.provider.bybit.client.BybitPriceFilter
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitSizeFilter
import io.plurex.sdk.provider.bybit.client.BybitV5Ticker
import java.math.BigDecimal
import org.junit.jupiter.api.Test

class BybitObserveTest {
  private fun instrument(
      symbol: String,
      base: String,
      quote: String,
      settle: String? = null,
      contract: BybitContractType? = null,
      status: String? = "Trading",
      type: String? = null,
  ) =
      BybitInstrument(
          symbol = symbol,
          baseCoin = base,
          quoteCoin = quote,
          lotSizeFilter = BybitSizeFilter(),
          priceFilter = BybitPriceFilter(BigDecimal("0.1")),
          settleCoin = settle,
          contractType = contract,
          status = status,
          symbolType = type,
      )

  @Test
  fun `what an instrument is of is kept in Bybit's word, and an empty word is none`() {
    val markets =
        bybitMarkets(
            BybitProductType.linear,
            listOf(
                instrument("BTCUSDT", "BTC", "USDT", type = ""),
                instrument("AMDSTOCKUSDT", "AMDSTOCK", "USDT", type = "stock"),
                instrument("OLDUSDT", "OLD", "USDT"),
            ),
            emptyList(),
        )

    assertThat(markets.map { it.underlying }).isEqualTo(listOf(null, "stock", null))
  }

  @Test
  fun `a spot instrument is a spot market with no settlement and its ticker's last price`() {
    val markets =
        bybitMarkets(
            BybitProductType.spot,
            listOf(instrument("BTCUSDT", "BTC", "USDT", settle = "")),
            listOf(BybitV5Ticker("BTCUSDT", lastPrice = BigDecimal("60000.10"))),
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
                "Trading",
                "60000.10",
                null,
                null,
                null))
  }

  @Test
  fun `the names of a contract's assets are kept exactly as Bybit sent them`() {
    val market =
        bybitMarkets(
                BybitProductType.linear,
                listOf(
                    instrument(
                        "1000PEPEUSDT",
                        "1000PEPE",
                        "USDT",
                        "USDT",
                        BybitContractType.LinearPerpetual)),
                emptyList(),
            )
            .single()

    assertThat(market.base).isEqualTo("1000PEPE")
    assertThat(market.settlement).isEqualTo("USDT")
    assertThat(market.kind).isEqualTo(MarketKind.PERPETUAL)
    assertThat(market.lastPrice).isEqualTo(null)
  }

  @Test
  fun `the kind is read from the contract type, and a contract with none is other`() {
    val kinds =
        bybitMarkets(
                BybitProductType.inverse,
                listOf(
                    instrument("BTCUSD", "BTC", "USD", "BTC", BybitContractType.InversePerpetual),
                    instrument("BTCUSDH27", "BTC", "USD", "BTC", BybitContractType.InverseFutures),
                    instrument("ODD", "BTC", "USD", "BTC", contract = null),
                ),
                emptyList(),
            )
            .map { it.kind }

    assertThat(kinds).containsExactly(MarketKind.PERPETUAL, MarketKind.FUTURE, MarketKind.OTHER)
  }

  @Test
  fun `an instrument given twice is taken as first given, and one not trading is kept`() {
    val markets =
        bybitMarkets(
            BybitProductType.linear,
            listOf(
                instrument("AUSDT", "A", "USDT", "USDT", status = "Closed"),
                instrument("AUSDT", "A", "USDT", "USDT", status = "Trading"),
            ),
            listOf(BybitV5Ticker("AUSDT", lastPrice = null)),
        )

    assertThat(markets.map { it.status to it.lastPrice }).containsExactly("Closed" to null)
  }
}
