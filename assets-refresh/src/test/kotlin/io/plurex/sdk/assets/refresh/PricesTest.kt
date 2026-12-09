package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import java.math.BigDecimal
import org.junit.jupiter.api.Test

class PricesTest {
  private fun price(vararg markets: ObservedMarket) = referencePrices(markets.toList())["BTC"]

  @Test
  fun `a reference price is of a market the name is the base of, quoted in USDT, USDC or USD`() {
    assertThat(price("BTC/USDT" at "100")?.price).isEqualTo(BigDecimal("100"))
    assertThat(price("BTC/USD" at "101")?.market).isEqualTo("spot/BTCUSD")
    assertThat(price("BTC/EUR" at "90", "ETH/BTC" at "0.05")).isNull()
  }

  @Test
  fun `a spot market is taken before a perpetual, and then the quotes in their order`() {
    val perpetual = market("BTC/USDT", "99", kind = MarketKind.PERPETUAL)

    assertThat(price(perpetual, "BTC/USD" at "101")?.price).isEqualTo(BigDecimal("101"))
    assertThat(price("BTC/USD" at "101", "BTC/USDC" at "102")?.price).isEqualTo(BigDecimal("102"))
    assertThat(price(perpetual)?.price).isEqualTo(BigDecimal("99"))
  }

  @Test
  fun `a market that is not trading, has no price or is dated gives no reference price`() {
    assertThat(price(market("BTC/USDT", "100", status = "Closed"))).isNull()
    assertThat(price("BTC/USDT" at null)).isNull()
    assertThat(price(market("BTC/USDT", "100", kind = MarketKind.FUTURE))).isNull()
  }

  @Test
  fun `a name is considered where a market it is in is trading with a price`() {
    val names =
        observedNames(
            observed(
                "bybit",
                market("BTC/USDT", "100", settlement = "USDC"),
                market("OLD/EUR", "1", status = "Closed"),
                "NEW/ZAR" at null,
            ))

    assertThat(names.all).isEqualTo(setOf("BTC", "USDT", "USDC", "OLD", "EUR", "NEW", "ZAR"))
    assertThat(names.considered).isEqualTo(setOf("BTC", "USDT", "USDC"))
    assertThat(names.quotes).isEqualTo(setOf("USDT"))
  }

  @Test
  fun `two prices agree when the larger is no more than the tolerance above the smaller`() {
    assertThat(agree(BigDecimal("100"), BigDecimal("105"))).isTrue()
    assertThat(agree(BigDecimal("105"), BigDecimal("100"))).isTrue()
    assertThat(agree(BigDecimal("100"), BigDecimal("105.01"))).isFalse()
    assertThat(agree(BigDecimal("0.00001"), BigDecimal("0.01"))).isFalse()
  }

  @Test
  fun `a price is near one within the stablecoin's band`() {
    assertThat(isNearOne(BigDecimal("0.98"))).isTrue()
    assertThat(isNearOne(BigDecimal("1.02"))).isTrue()
    assertThat(isNearOne(BigDecimal("1.021"))).isFalse()
    assertThat(isNearOne(BigDecimal("0.979"))).isFalse()
  }
}
