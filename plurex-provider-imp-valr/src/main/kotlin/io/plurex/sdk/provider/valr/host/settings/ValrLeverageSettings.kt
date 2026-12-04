package io.plurex.sdk.provider.valr.host.settings

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.provider.valr.client.ValrAccountLeverageInformation
import io.plurex.sdk.provider.valr.client.ValrAccountMarginStatus
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.ValrSetLeverageRequest
import java.math.BigDecimal

/**
 * An account's leverage on VALR, which is set for each perpetual. Whether a market has the setting,
 * and what it accepts for it, is for whoever calls to have checked against the market: nothing here
 * asks.
 */
class ValrLeverageSettings(private val client: ValrClientApi) {

  suspend fun get(credential: Credential.ApiKey, instrument: Instrument): MarketLeverageSetting =
      client.marketLeverageSetting(credential, instrument, client.accountMarginStatus(credential))

  /**
   * VALR takes leverage as a whole number, and answers that it has taken the setting and no more,
   * so what is returned is the leverage asked for. An account with futures off has leverage
   * disabled, which no set turns on: the account is asked for first, and the set is refused with
   * [ErrorCodes.REJECTED] before VALR is asked to make it.
   */
  suspend fun set(
      credential: Credential.ApiKey,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting {
    val multiple =
        try {
          leverage.intValueExact()
        } catch (e: ArithmeticException) {
          throw invalidLeverage("VALR takes leverage as a whole number")
        }
    if (!client.accountMarginStatus(credential).futuresEnabled)
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.REJECTED,
                "Leverage is off for the account at VALR, which has futures off: it is turned on " +
                    "at VALR"))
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

private fun invalidLeverage(message: String): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(
            code = ErrorCodes.VALIDATION_FAILED,
            message = message,
            issues = listOf(ExecutionError.Issue("leverage", message)),
        ))
