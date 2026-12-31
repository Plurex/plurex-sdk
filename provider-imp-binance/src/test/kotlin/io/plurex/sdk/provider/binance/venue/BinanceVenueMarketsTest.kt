package io.plurex.sdk.provider.binance.venue

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.provider.binance.client.BinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceFundingInfo
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbolStatus
import io.plurex.sdk.provider.binance.decoded
import io.plurex.sdk.provider.binance.isNumber
import kotlin.time.Instant
import org.junit.jupiter.api.Test

/** Tests the venue's markets, with exchange information recorded from Binance's production API. */
class BinanceVenueMarketsTest {
  private val now = Instant.parse("2026-12-03T00:00:00Z")

  private fun markets(product: BinanceProduct): List<VenueMarket> {
    val funding =
        if (product == BinanceProduct.usdm)
            decoded<List<BinanceFundingInfo>>("usdm-fundingInfo.json").associateBy { it.symbol }
        else emptyMap()
    return decoded<BinanceExchangeInfo>("${product.name}-exchangeInfo.json").symbols.mapNotNull {
      it.toVenueMarket(product, funding[it.symbol], now)
    }
  }

  private val all = BinanceProduct.entries.flatMap { markets(it) }

  private fun market(name: String) = all.single { it.instrument.name() == name }

  @Test
  fun `the venue lists spot, the perpetuals and the dated futures, each in its API's group`() {
    assertThat(all.map { "${it.instrument.name()} ${it.streamGroup}" })
        .containsExactlyInAnyOrder(
            "ETH-BTC-SPOT spot",
            "NEO-BTC-SPOT spot",
            "BTC-USDT-SPOT spot",
            "BTC-USDT-PERP usdm",
            "OMG-USDT-PERP usdm",
            "GAIB-USDT-PERP usdm",
            "XAU-USDT-PERP usdm",
            "BTC-USDT-FUT_20261225 usdm",
            "BTC-USD-PERPINV coinm",
            "ETH-USD-PERPINV coinm",
            "BTC-USD-FUTINV_20261225 coinm",
        )
    assertThat(market("BTC-USDT-FUT_20261225").product).isEqualTo(BinanceProduct.usdm)
    assertThat(market("BTC-USD-PERPINV").symbol).isEqualTo("BTCUSD_PERP")
  }

  @Test
  fun `a market's grid and contract are its symbol's`() {
    val spot = market("BTC-USDT-SPOT")
    assertThat(spot.increments.price).isNumber("0.01")
    assertThat(spot.increments.size).isNumber("0.00001")
    assertThat(spot.contractDetails.contractType).isEqualTo(ContractType.SPOT)
    assertThat(spot.fundingTerms).isNull()

    val inverse = market("BTC-USD-FUTINV_20261225")
    assertThat(inverse.contractDetails.contractType).isEqualTo(ContractType.INVERSE)
    assertThat(inverse.contractDetails.contractSize).isNumber("100")
    assertThat(inverse.contractDetails.contractSizeAsset).isEqualTo("USD")
    assertThat(inverse.contractDetails.settlementAsset).isEqualTo("BTC")
    assertThat(inverse.fundingTerms).isNull()
    assertThat(market("BTC-USDT-PERP").fundingTerms).isNotNull()
  }

  @Test
  fun `only a symbol that is trading is trading, and Binance's other words are kept or read`() {
    assertThat(market("BTC-USDT-SPOT").status).isEqualTo(VenueMarketStatus.Trading)
    assertThat(market("NEO-BTC-SPOT").status).isEqualTo(VenueMarketStatus.Other("BREAK"))
    assertThat(market("GAIB-USDT-PERP").status)
        .isEqualTo(VenueMarketStatus.Other("PENDING_TRADING"))
    // A contract is settling until its delivery time has passed, and delisted after that.
    val later = now.toEpochMilliseconds() + 1
    val earlier = now.toEpochMilliseconds() - 1
    assertThat(binanceVenueStatus(BinanceSymbolStatus.SETTLING, later, now))
        .isEqualTo(VenueMarketStatus.Settling)
    assertThat(binanceVenueStatus(BinanceSymbolStatus.SETTLING, earlier, now))
        .isEqualTo(VenueMarketStatus.Delisted)
    assertThat(binanceVenueStatus(BinanceSymbolStatus.DELIVERING, null, now))
        .isEqualTo(VenueMarketStatus.Settling)
    assertThat(binanceVenueStatus(BinanceSymbolStatus.CLOSE, null, now))
        .isEqualTo(VenueMarketStatus.Delisted)
    assertThat(binanceVenueStatus(null, null, now)).isEqualTo(VenueMarketStatus.Other("not given"))
  }

  @Test
  fun `a symbol of an asset the contract cannot name is left out`() {
    val symbol =
        decoded<BinanceExchangeInfo>("spot-exchangeInfo.json").symbols.first {
          it.symbol == "BTCUSDT"
        }
    fun named(base: String) =
        symbol
            .copy(symbol = "${base}USDT", baseAsset = base)
            .toVenueMarket(BinanceProduct.spot, null, now)
    assertThat(named("A COIN")).isNull()
    assertThat(named("币安人生")?.instrument).isEqualTo(Instrument.Spot("币安人生", "USDT"))
  }
}
