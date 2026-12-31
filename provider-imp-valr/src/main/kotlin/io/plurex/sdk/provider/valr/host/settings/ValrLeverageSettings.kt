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
 * An account's leverage on VALR, which is set separately for each perpetual. The caller must first
 * check that the market has the setting and accepts the value. This class does not check either.
 */
class ValrLeverageSettings(private val client: ValrClientApi) {

  suspend fun get(credential: Credential.ApiKey, instrument: Instrument): MarketLeverageSetting =
      client.marketLeverageSetting(credential, instrument, client.accountMarginStatus(credential))

  /**
   * Sets the leverage. VALR takes only a whole number. Its answer only confirms the change, so this
   * returns the requested leverage. If futures are off, the account's leverage is disabled and
   * setting it would not enable it. The account status is therefore read first, and the call is
   * refused with [ErrorCodes.REJECTED] before the change is sent.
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
          throw invalidLeverage("VALR accepts leverage only as a whole number")
        }
    if (!client.accountMarginStatus(credential).futuresEnabled)
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.REJECTED,
                "Leverage is off for the account because futures are off: turn futures on at " +
                    "VALR"))
    client.setAccountLeverage(credential, instrument, ValrSetLeverageRequest(multiple))
    return MarketLeverageSetting.Enabled(leverage)
  }
}

/**
 * A market's leverage, for both the leverage query and the market state. VALR sets leverage for
 * each futures pair, and only on an account with futures enabled.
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
