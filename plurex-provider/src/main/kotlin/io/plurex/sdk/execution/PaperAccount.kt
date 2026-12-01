package io.plurex.sdk.execution

import java.math.BigDecimal

/**
 * The fees charged on a fill, each as a percentage of the value traded: `0.05` is five hundredths
 * of one percent, and a rate below zero is a rebate. [fractionDigits] is how many digits after the
 * point a fee is rounded to, where the host rounds one.
 */
data class FeeRates(
    val makerPercent: BigDecimal,
    val takerPercent: BigDecimal,
    val fractionDigits: Int? = null,
)

/**
 * The rates of the markets whose instrument's name [instrumentPattern] matches, a regular
 * expression, in place of a tier's own. [label] says which markets those are, for a person.
 */
data class InstrumentFeeRates(
    val label: String,
    val instrumentPattern: String,
    val rates: FeeRates,
)

/** One schedule of fees a paper account can be on. At most one override matches a market. */
data class FeeTier(
    val id: Int,
    val name: String,
    val defaultRates: FeeRates,
    val instrumentOverrides: List<InstrumentFeeRates> = emptyList(),
)

/** The tiers a paper account can be on, and the one it is on. */
data class FeeSettings(val tiers: List<FeeTier>, val selectedTier: Int)

/**
 * What a paper host has that an exchange's has not, with the calls of the contract
 * `plurex.paper.v1` and the same meaning: an account's simulated funds are put in and taken out by
 * a call, and it chooses the fees it is charged. A host that is a paper host is this as well as an
 * [ExecutionHost], and a gateway serves `PaperAccountService` for it.
 *
 * Each call takes the account's [Credential], a [Credential.PaperApiKey], as a call on the account
 * does. A deposit and a withdrawal answer with the wallet as they left it, and a change of tier
 * with the settings as it left them.
 */
interface PaperAccountHost {
  suspend fun getFeeSettings(credential: Credential): FeeSettings

  /** The rates the account is charged in one market, on the tier it is on. */
  suspend fun getFeeRates(credential: Credential, instrument: Instrument): FeeRates

  /** Throws with [ErrorCodes.REJECTED] when the host offers no tier of this ID. */
  suspend fun setFeeTier(credential: Credential, tier: Int): FeeSettings

  suspend fun deposit(credential: Credential, amount: AssetValue): Wallet

  /** Throws with [ErrorCodes.INSUFFICIENT_FUNDS] when the account has less available. */
  suspend fun withdraw(credential: Credential, amount: AssetValue): Wallet
}
