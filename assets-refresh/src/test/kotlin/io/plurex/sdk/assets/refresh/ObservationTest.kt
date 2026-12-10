package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.isEqualTo
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Instant
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ObservationTest {
  private val at = Instant.parse("2026-12-09T10:00:00.123Z")

  private fun market(product: String, symbol: String, settlement: String? = null) =
      ObservedMarket(
          product,
          symbol,
          "BTC",
          "USDT",
          settlement,
          MarketKind.SPOT,
          "Trading",
          null,
          null,
          null,
          null)

  @Test
  fun `the markets are in order of product and then of symbol, and the time is to the second`() {
    val observed =
        observation(
            "bybit",
            at,
            listOf(market("spot", "B"), market("linear", "Z"), market("spot", "A")),
        )

    assertThat(observed.observedAt).isEqualTo("2026-12-09T10:00:00Z")
    assertThat(observed.markets.map { it.product to it.symbol })
        .isEqualTo(listOf("linear" to "Z", "spot" to "A", "spot" to "B"))
  }

  @Test
  fun `the file is pretty-printed, with a field that has no value as null`() {
    val observed =
        observation(
            "bybit",
            at,
            listOf(
                ObservedMarket(
                    "spot",
                    "BTCUSDT",
                    "BTC",
                    "USDT",
                    null,
                    MarketKind.SPOT,
                    "Trading",
                    "60000.1",
                    "COIN",
                    null,
                    null)),
        )

    assertThat(observed.toJson())
        .isEqualTo(
            """
            {
              "provider": "bybit",
              "observedAt": "2026-12-09T10:00:00Z",
              "markets": [
                {
                  "product": "spot",
                  "symbol": "BTCUSDT",
                  "base": "BTC",
                  "quote": "USDT",
                  "settlement": null,
                  "kind": "spot",
                  "status": "Trading",
                  "lastPrice": "60000.1",
                  "underlying": "COIN",
                  "baseDecimals": null,
                  "quoteDecimals": null
                }
              ]
            }
            """
                .trimIndent() + "\n")
  }

  @Test
  fun `a price is written as a plain decimal, with no exponent, and a price of zero is none`() {
    assertThat(BigDecimal("1E-7").lastPrice()).isEqualTo("0.0000001")
    assertThat(BigDecimal("6.00E+4").lastPrice()).isEqualTo("60000")
    assertThat(BigDecimal("60000.10").lastPrice()).isEqualTo("60000.10")
    assertThat(BigDecimal("0.00000000").lastPrice()).isEqualTo(null)
    assertThat((null as BigDecimal?).lastPrice()).isEqualTo(null)
  }

  @Test
  fun `the file is named for its provider, in a directory that is made`(@TempDir dir: Path) {
    val observed = observation("valr", at, listOf(market("spot", "BTCZAR")))

    val file = observed.writeTo(dir.resolve("workspace").resolve("observed"))

    assertThat(file).isEqualTo(dir.resolve("workspace/observed/valr.json"))
    assertThat(Files.readString(file)).isEqualTo(observed.toJson())
  }
}
