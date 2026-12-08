package io.plurex.sdk.provider.bybit

import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitInstrument
import io.plurex.sdk.provider.bybit.client.BybitProductType

fun Instrument.toBybitProductType(): BybitProductType = type.toBybitProductType()

fun Instrument.toBybitSymbol(): String =
    when {
      type == InstrumentType.PERP && quote.equals("USDC", ignoreCase = true) ->
          "${base.uppercase()}PERP"
      else -> "${base.uppercase()}${quote.uppercase()}"
    }

fun InstrumentType.toBybitProductType(): BybitProductType =
    when (this) {
      InstrumentType.SPOT -> BybitProductType.spot
      InstrumentType.PERP -> BybitProductType.linear
      InstrumentType.PERP_INV -> BybitProductType.inverse
      InstrumentType.FUTURE,
      InstrumentType.FUTURE_INV,
      InstrumentType.OPTION ->
          throw IllegalArgumentException("Unsupported Bybit instrument type: $this")
    }

fun BybitProductType.supportsInstrumentType(type: InstrumentType): Boolean =
    when (this) {
      BybitProductType.spot -> type == InstrumentType.SPOT
      BybitProductType.linear -> type == InstrumentType.PERP
      BybitProductType.inverse -> type == InstrumentType.PERP_INV
      BybitProductType.option -> false
    }

fun BybitProductType.toInstrumentType(): InstrumentType =
    when (this) {
      BybitProductType.spot -> InstrumentType.SPOT
      BybitProductType.linear -> InstrumentType.PERP
      BybitProductType.inverse -> InstrumentType.PERP_INV
      BybitProductType.option ->
          throw IllegalArgumentException("Bybit option category does not identify an option market")
    }

/** The instrument an instruments-info entry lists, or null for dated futures and options. */
fun BybitInstrument.toInstrument(category: BybitProductType): Instrument? =
    when (category) {
      BybitProductType.spot -> Instrument.Spot(baseCoin, quoteCoin)
      BybitProductType.linear ->
          if (contractType == BybitContractType.LinearPerpetual)
              Instrument.Perp(baseCoin, quoteCoin)
          else null
      BybitProductType.inverse ->
          if (contractType == BybitContractType.InversePerpetual)
              Instrument.PerpInv(baseCoin, quoteCoin)
          else null
      BybitProductType.option -> null
    }
