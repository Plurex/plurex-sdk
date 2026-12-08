package io.plurex.sdk.execution

import java.math.BigDecimal

/**
 * The fees charged on a fill, each as a percentage of the value traded: `0.05` is five hundredths
 * of one percent, and a rate below zero is a rebate. [fractionDigits] is the number of digits after
 * the decimal point that a fee is rounded to, when the host rounds fees.
 */
data class FeeRates(
    val makerPercent: BigDecimal,
    val takerPercent: BigDecimal,
    val fractionDigits: Int? = null,
)

/**
 * Rates that replace a tier's own rates in the markets whose instrument name matches
 * [instrumentPattern], a regular expression. [label] describes those markets for a person to read.
 */
data class InstrumentFeeRates(
    val label: String,
    val instrumentPattern: String,
    val rates: FeeRates,
)

/** One fee schedule a paper account can be on. At most one of its overrides matches any market. */
data class FeeTier(
    val id: Int,
    val name: String,
    val defaultRates: FeeRates,
    val instrumentOverrides: List<InstrumentFeeRates> = emptyList(),
)

/** The tiers a paper account can be on, and the one it is on. */
data class FeeSettings(val tiers: List<FeeTier>, val selectedTier: Int)

/**
 * What a paper host has that an exchange's host does not, with the calls of the contract
 * `plurex.paper.v1` and the same meaning: simulated funds are deposited into and withdrawn from an
 * account by a call, and the account chooses the fees it is charged. A paper host implements this
 * as well as [ExecutionHost], and a gateway then serves `PaperAccountService` for it.
 *
 * Each call takes the account's [Credential], a [Credential.PaperApiKey], just as other calls on
 * the account do. A deposit or a withdrawal returns the wallet as it is afterwards, and a change of
 * tier returns the settings as they are afterwards.
 */
interface PaperAccountHost {
  suspend fun getFeeSettings(credential: Credential): FeeSettings

  /** The rates the account is charged in one market, on the tier it is on. */
  suspend fun getFeeRates(credential: Credential, instrument: Instrument): FeeRates

  /** Throws with [ErrorCodes.REJECTED] when the host has no tier with this ID. */
  suspend fun setFeeTier(credential: Credential, tier: Int): FeeSettings

  suspend fun deposit(credential: Credential, amount: AssetValue): Wallet

  /**
   * Throws with [ErrorCodes.INSUFFICIENT_FUNDS] when the account has less than this amount
   * available.
   */
  suspend fun withdraw(credential: Credential, amount: AssetValue): Wallet
}
