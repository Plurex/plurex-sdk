package io.plurex.sdk.provider.valr.host.settings

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.provider.valr.FakeValrClient
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.ValrExecutionHost
import io.plurex.sdk.provider.valr.client.ValrAccountLeverageInformation
import io.plurex.sdk.provider.valr.client.ValrAccountMarginStatus
import io.plurex.sdk.provider.valr.client.ValrSetLeverageRequest
import io.plurex.sdk.provider.valr.warmMarkets
import io.plurex.sdk.provider.valr.withMarkets
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrLeverageSettingsTest {
  private val account = Credential.ApiKey(VALR_ID, "key", "secret")
  private val perp = Instrument.Perp("BTC", "USDT")
  private val spot = Instrument.Spot("BTC", "USDT")

  /** An account with futures on, in markets whose perpetual takes one to ten times. */
  private val client = FakeValrClient().apply { withMarkets() }
  private val settings = ValrLeverageSettings(client)

  /** The host, which holds a call to the market's own spec before the settings are asked. */
  private val host = ValrExecutionHost(client, warmMarkets(client))

  private val testObj =
      object {
        suspend fun get(credential: Credential, instrument: Instrument) =
            host.getMarketLeverage(credential, instrument)

        suspend fun set(credential: Credential, instrument: Instrument, leverage: BigDecimal) =
            host.setMarketLeverage(credential, instrument, leverage)
      }

  private fun errorOf(call: suspend () -> Any?): ExecutionError? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)?.error

  @Test
  fun `an account with futures off has leverage disabled, as its market state says`() {
    client.marginStatus = { ValrAccountMarginStatus(marginEnabled = true, futuresEnabled = false) }

    val actual = runBlocking { testObj.get(account, perp) }

    assertThat(actual).isEqualTo(MarketLeverageSetting.Disabled)
    assertThat(client.calls).containsExactly("accountMarginStatus")
  }

  @Test
  fun `a leverage set while futures are off is rejected, and VALR is not asked to set it`() {
    client.marginStatus = { ValrAccountMarginStatus(marginEnabled = true, futuresEnabled = false) }

    val error = errorOf { testObj.set(account, perp, BigDecimal("10")) }

    assertThat(error?.code).isEqualTo(ErrorCodes.REJECTED)
    assertThat(client.leverageSets).isEmpty()
    assertThat(runBlocking { testObj.get(account, perp) }).isEqualTo(MarketLeverageSetting.Disabled)
  }

  @Test
  fun `the leverage of a perpetual is what VALR reports for the pair`() {
    client.leverage = { ValrAccountLeverageInformation(leverageMultiple = 15.0) }

    val actual = runBlocking { testObj.get(account, perp) }

    assertThat(actual).isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("15.0")))
  }

  @Test
  fun `a leverage VALR does not report is unknown`() {
    val actual = runBlocking { testObj.get(account, perp) }

    assertThat(actual).isInstanceOf(MarketLeverageSetting.Unknown::class)
  }

  @Test
  fun `leverage is set as a whole multiple, and answered as it was asked`() {
    val actual = runBlocking { testObj.set(account, perp, BigDecimal("10")) }

    assertThat(actual).isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("10")))
    assertThat(client.leverageSets).containsExactly(perp to ValrSetLeverageRequest(10))
  }

  @Test
  fun `a leverage outside the market's range or off its step is refused before VALR is called`() {
    for (leverage in listOf("0", "0.5", "11", "2.5", "-3")) {
      val error = errorOf { testObj.set(account, perp, BigDecimal(leverage)) }

      assertThat(error?.code, name = leverage).isEqualTo(ErrorCodes.VALIDATION_FAILED)
      assertThat(error?.issues?.map { it.path }, name = leverage).isEqualTo(listOf("leverage"))
    }
    assertThat(client.leverageSets).isEmpty()
  }

  @Test
  fun `a leverage that is not a whole number is refused by the settings themselves`() {
    val error = errorOf { settings.set(account, perp, BigDecimal("2.5")) }

    assertThat(error?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(error?.issues?.map { it.path }).isEqualTo(listOf("leverage"))
    assertThat(client.leverageSets).isEmpty()
  }

  @Test
  fun `the ends of the range are accepted`() {
    runBlocking {
      testObj.set(account, perp, BigDecimal("1"))
      testObj.set(account, perp, BigDecimal("10.0"))
    }

    assertThat(client.leverageSets.map { it.second.leverageMultiple }).containsExactly(1, 10)
  }

  @Test
  fun `a market with no leverage has none to read or set`() {
    assertThat(errorOf { testObj.get(account, spot) }?.code).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(errorOf { testObj.set(account, spot, BigDecimal("2")) }?.code)
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(errorOf { testObj.get(account, Instrument.PerpInv("BTC", "USD")) }?.code)
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(errorOf { testObj.get(account, Instrument.Perp("SOL", "USDT")) }?.code)
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(client.calls).isEmpty()
  }
}
