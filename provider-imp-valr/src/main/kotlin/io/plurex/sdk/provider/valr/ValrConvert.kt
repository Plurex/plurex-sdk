package io.plurex.sdk.provider.valr

import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.provider.valr.client.ValrCurrencyPair
import io.plurex.sdk.provider.valr.client.ValrCurrencyPairTypes

fun Instrument.toValrSymbol(): String =
    when (type) {
      InstrumentType.SPOT -> "$base$quote"
      InstrumentType.PERP -> "$base${quote}PERP"
      InstrumentType.PERP_INV,
      InstrumentType.FUTURE,
      InstrumentType.FUTURE_INV,
      InstrumentType.OPTION -> throw IllegalArgumentException("$this not supported on Valr")
    }

/** The instrument a currency pair lists, or null for a pair that is neither spot nor perpetual. */
fun ValrCurrencyPair.toInstrument(): Instrument? =
    when (currencyPairType) {
      ValrCurrencyPairTypes.SPOT -> Instrument.Spot(baseCurrency, quoteCurrency)
      ValrCurrencyPairTypes.FUTURE -> Instrument.Perp(baseCurrency, quoteCurrency)
      else -> null
    }
