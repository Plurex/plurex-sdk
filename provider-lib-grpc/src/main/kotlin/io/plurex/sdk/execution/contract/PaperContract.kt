package io.plurex.sdk.execution.contract

import io.plurex.sdk.execution.FeeRates
import io.plurex.sdk.execution.FeeSettings
import io.plurex.sdk.execution.FeeTier
import io.plurex.sdk.execution.InstrumentFeeRates
import io.plurex.sdk.paper.v1.FeeRates as FeeRatesP
import io.plurex.sdk.paper.v1.FeeSettings as FeeSettingsP
import io.plurex.sdk.paper.v1.FeeTier as FeeTierP
import io.plurex.sdk.paper.v1.InstrumentFeeRates as InstrumentFeeRatesP

// Converts the types that only a paper account has between the model and the contract
// `plurex.paper.v1`.

fun FeeRates.toContract(): FeeRatesP {
  val rates =
      FeeRatesP.newBuilder()
          .setMakerPercent(makerPercent.text())
          .setTakerPercent(takerPercent.text())
  fractionDigits?.let { rates.setFractionDigits(it) }
  return rates.build()
}

fun FeeRatesP.toModel(): FeeRates =
    FeeRates(
        makerPercent = makerPercent.decimal(),
        takerPercent = takerPercent.decimal(),
        fractionDigits = fractionDigits.takeIf { hasFractionDigits() })

fun InstrumentFeeRates.toContract(): InstrumentFeeRatesP =
    InstrumentFeeRatesP.newBuilder()
        .setLabel(label)
        .setInstrumentPattern(instrumentPattern)
        .setRates(rates.toContract())
        .build()

fun InstrumentFeeRatesP.toModel(): InstrumentFeeRates =
    InstrumentFeeRates(label, instrumentPattern, rates.toModel())

fun FeeTier.toContract(): FeeTierP =
    FeeTierP.newBuilder()
        .setId(id)
        .setName(name)
        .setDefaultRates(defaultRates.toContract())
        .addAllInstrumentOverrides(instrumentOverrides.map { it.toContract() })
        .build()

fun FeeTierP.toModel(): FeeTier =
    FeeTier(id, name, defaultRates.toModel(), instrumentOverridesList.map { it.toModel() })

fun FeeSettings.toContract(): FeeSettingsP =
    FeeSettingsP.newBuilder()
        .addAllTiers(tiers.map { it.toContract() })
        .setSelectedTier(selectedTier)
        .build()

fun FeeSettingsP.toModel(): FeeSettings = FeeSettings(tiersList.map { it.toModel() }, selectedTier)
