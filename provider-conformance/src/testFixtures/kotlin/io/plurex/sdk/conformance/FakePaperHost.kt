package io.plurex.sdk.conformance

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.FeeRates
import io.plurex.sdk.execution.FeeSettings
import io.plurex.sdk.execution.FeeTier
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentFeeRates
import io.plurex.sdk.execution.PaperAccountHost
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.name
import java.math.BigDecimal

/**
 * A small paper host in memory. It is the fake exchange with a paper key for its one account, plus
 * the features that only a paper account has. It has two fee tiers, and the account starts on the
 * first, which has different rates for perpetuals.
 */
class FakePaperHost(
    val fake: FakeExecutionHost =
        FakeExecutionHost(
            account = Credential.ApiKey(ID, "plxp_key", "secret"), models = FakeExecutionHost.ID)
) : ExecutionHost by fake, PaperAccountHost {
  val account: Credential
    get() = fake.account

  private var selected = TIERS.first().id

  override suspend fun getFeeSettings(credential: Credential): FeeSettings {
    fake.requireKnown(credential)
    return FeeSettings(TIERS, selected)
  }

  override suspend fun getFeeRates(credential: Credential, instrument: Instrument): FeeRates {
    fake.requireKnown(credential)
    val tier = TIERS.first { it.id == selected }
    return tier.instrumentOverrides
        .firstOrNull { Regex(it.instrumentPattern).matches(instrument.name()) }
        ?.rates ?: tier.defaultRates
  }

  override suspend fun setFeeTier(credential: Credential, tier: Int): FeeSettings {
    fake.requireKnown(credential)
    if (TIERS.none { it.id == tier })
        throw ExecutionHostException(
            ExecutionError(ErrorCodes.REJECTED, "The host offers no fee tier $tier"))
    selected = tier
    return FeeSettings(TIERS, selected)
  }

  override suspend fun deposit(credential: Credential, amount: AssetValue): Wallet =
      fake.fund(credential, amount)

  override suspend fun withdraw(credential: Credential, amount: AssetValue): Wallet =
      fake.fund(credential, amount.copy(value = amount.value.negate()))

  companion object {
    const val ID = "fake-paper"

    val TIERS =
        listOf(
            FeeTier(
                id = 1,
                name = "Standard",
                defaultRates = FeeRates(BigDecimal("0.1"), BigDecimal("0.1")),
                instrumentOverrides =
                    listOf(
                        InstrumentFeeRates(
                            label = "Perpetuals",
                            instrumentPattern = ".*-PERP(INV)?",
                            rates = FeeRates(BigDecimal("0.02"), BigDecimal("0.055"), 8)))),
            FeeTier(
                id = 2,
                name = "VIP",
                defaultRates = FeeRates(BigDecimal("-0.005"), BigDecimal("0.04"))))
  }
}
