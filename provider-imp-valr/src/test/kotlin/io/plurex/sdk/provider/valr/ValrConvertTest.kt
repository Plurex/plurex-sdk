package io.plurex.sdk.provider.valr

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.valr.client.ValrCurrencyPair
import java.math.BigDecimal
import org.junit.jupiter.api.Test

class ValrConvertTest {
  @Test
  fun `a spot symbol is base then quote, and a perpetual's ends PERP`() {
    assertThat(Instrument.Spot("BTC", "ZAR").toValrSymbol()).isEqualTo("BTCZAR")
    assertThat(Instrument.Perp("BTC", "USDT").toValrSymbol()).isEqualTo("BTCUSDTPERP")
  }

  @Test
  fun `an instrument VALR has no market for has no symbol`() {
    val failure = runCatching { Instrument.PerpInv("BTC", "USD").toValrSymbol() }.exceptionOrNull()
    assertThat(failure).isNotNull().isInstanceOf(IllegalArgumentException::class)
  }

  @Test
  fun `a currency pair is the spot or perpetual instrument it lists, and no other`() {
    assertThat(pair("SPOT").toInstrument()).isEqualTo(Instrument.Spot("BTC", "USDT"))
    assertThat(pair("FUTURE").toInstrument()).isEqualTo(Instrument.Perp("BTC", "USDT"))
    assertThat(pair("OTHER").toInstrument()).isEqualTo(null)
  }

  private fun pair(type: String) =
      ValrCurrencyPair(
          symbol = "BTCUSDT",
          baseCurrency = "BTC",
          quoteCurrency = "USDT",
          active = true,
          minBaseAmount = BigDecimal("0.00001"),
          maxBaseAmount = BigDecimal("10"),
          minQuoteAmount = BigDecimal("1"),
          maxQuoteAmount = BigDecimal("1000000"),
          tickSize = BigDecimal("1"),
          baseDecimalPlaces = 8,
          currencyPairType = type,
          marginTradingAllowed = false)
}
