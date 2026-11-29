package io.plurex.sdk.provider.valr.host.settings

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketLeverageSpec
import io.plurex.sdk.provider.valr.client.ValrAccountLeverageInformation
import io.plurex.sdk.provider.valr.client.ValrAccountMarginStatus
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.ValrSetLeverageRequest
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.onValr
import java.math.BigDecimal

/**
 * An account's leverage on VALR, which is set for each perpetual. A market with no leverage, which
 * is every spot market, is refused as not supported, as the market's own specs say.
 */
class ValrLeverageSettings(
    private val client: ValrClientApi,
    private val markets: MarketCatalogue,
) {

  suspend fun get(credential: Credential.ApiKey, instrument: Instrument): MarketLeverageSetting {
    val spec = markets.get(instrument.onValr()).settingSpecs.leverage
    if (spec == null || !spec.supportsGet) throw noLeverage("read", instrument)
    return client.marketLeverageSetting(
        credential, instrument, client.accountMarginStatus(credential))
  }

  /**
   * Sets the leverage once it is one the market accepts. VALR answers that it has taken the
   * setting, and no more, so what is returned is the leverage asked for.
   */
  suspend fun set(
      credential: Credential.ApiKey,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting {
    val spec =
        markets.get(instrument.onValr()).settingSpecs.leverage?.takeIf { it.setEffectScope != null }
            ?: throw noLeverage("set", instrument)
    spec.requireAccepts(leverage)
    val multiple =
        try {
          leverage.intValueExact()
        } catch (e: ArithmeticException) {
          throw invalidLeverage("VALR takes leverage as a whole number")
        }
    client.setAccountLeverage(credential, instrument, ValrSetLeverageRequest(multiple))
    return MarketLeverageSetting.Enabled(leverage)
  }
}

/**
 * A market's leverage as the leverage query and the market state both report it: VALR sets leverage
 * per futures pair, and only on an account with futures enabled.
 */
internal suspend fun ValrClientApi.marketLeverageSetting(
    credential: Credential.ApiKey,
    instrument: Instrument,
    marginStatus: ValrAccountMarginStatus,
): MarketLeverageSetting =
    if (!marginStatus.futuresEnabled) MarketLeverageSetting.Disabled
    else accountLeverageInformation(credential, instrument).toLeverageSetting()

internal fun ValrAccountLeverageInformation.toLeverageSetting(): MarketLeverageSetting =
    leverageMultiple?.let { MarketLeverageSetting.Enabled(it.toBigDecimal()) }
        ?: MarketLeverageSetting.Unknown("VALR did not report a leverage multiple")

/**
 * Holds [leverage] to this spec: within its range, and its least value plus a whole number of
 * steps. Throws with [ErrorCodes.VALIDATION_FAILED] otherwise.
 */
internal fun MarketLeverageSpec.requireAccepts(leverage: BigDecimal) {
  if (leverage < min || leverage > max)
      throw invalidLeverage(
          "The leverage must be from ${min.toPlainString()} to ${max.toPlainString()}")
  if (step.signum() > 0 && (leverage - min).remainder(step).signum() != 0)
      throw invalidLeverage(
          "The leverage must be ${min.toPlainString()} plus a multiple of ${step.toPlainString()}")
}

private fun invalidLeverage(message: String): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(
            code = ErrorCodes.VALIDATION_FAILED,
            message = message,
            issues = listOf(ExecutionError.Issue("leverage", message)),
        ))

private fun noLeverage(what: String, instrument: Instrument): ExecutionHostException =
    valrError(ErrorCodes.NOT_SUPPORTED, "VALR has no leverage to $what in $instrument")
