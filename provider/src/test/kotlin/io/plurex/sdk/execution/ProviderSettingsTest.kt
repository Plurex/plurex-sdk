package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import org.junit.jupiter.api.Test

class ProviderSettingsTest {
  private val environment =
      mapOf(
          "PLUREX_PROVIDER_BINANCE_SPOT_REST_URL" to " https://testnet.binance.vision ",
          "PLUREX_PROVIDER_BINANCE_COMPONENTS" to "  ",
          "PLUREX_PROVIDER_MY_BROKER_REST_URL" to "https://sandbox.example",
      )

  @Test
  fun `a setting is the variable named for its provider and itself`() {
    val settings = ProviderSettings("binance", environment::get)

    assertThat(settings.variable("spot rest url"))
        .isEqualTo("PLUREX_PROVIDER_BINANCE_SPOT_REST_URL")
    assertThat(settings["spot rest url"]).isEqualTo("https://testnet.binance.vision")
    assertThat(ProviderSettings("my-broker", environment::get)["rest_url"])
        .isEqualTo("https://sandbox.example")
  }

  @Test
  fun `a setting that is not set or is blank is absent`() {
    val settings = ProviderSettings("binance", environment::get)

    assertThat(settings["usdm rest url"]).isNull()
    assertThat(settings["components"]).isNull()
  }

  private fun settings(env: String?) =
      ProviderSettings("bybit") { name -> env.takeIf { name == "PLUREX_PROVIDER_BYBIT_ENV" } }

  private fun messageOf(call: () -> Any?): String? = runCatching(call).exceptionOrNull()?.message

  @Test
  fun `the environment is the one the setting names, and production where it names none`() {
    val all = ProviderEnvironment.entries.toSet()

    assertThat(ProviderEnvironment.from(settings(null), "Bybit", all))
        .isEqualTo(ProviderEnvironment.PROD)
    assertThat(ProviderEnvironment.from(settings(" "), "Bybit", all))
        .isEqualTo(ProviderEnvironment.PROD)
    assertThat(ProviderEnvironment.from(settings("prod"), "Bybit", all))
        .isEqualTo(ProviderEnvironment.PROD)
    assertThat(ProviderEnvironment.from(settings("test"), "Bybit", all))
        .isEqualTo(ProviderEnvironment.TEST)
    assertThat(ProviderEnvironment.from(settings("Demo"), "Bybit", all))
        .isEqualTo(ProviderEnvironment.DEMO)
  }

  @Test
  fun `a value that names no environment, or one the exchange does not have, is refused`() {
    val all = ProviderEnvironment.entries.toSet()

    assertThat(messageOf { ProviderEnvironment.from(settings("testnet"), "Bybit", all) })
        .isEqualTo("PLUREX_PROVIDER_BYBIT_ENV is 'testnet': it must be one of prod, test, demo")
    assertThat(
            messageOf {
              ProviderEnvironment.from(
                  settings("demo"),
                  "Bybit",
                  setOf(ProviderEnvironment.PROD, ProviderEnvironment.TEST))
            })
        .isEqualTo(
            "PLUREX_PROVIDER_BYBIT_ENV is 'demo': Bybit has no demo environment. It has prod, test")
  }

  @Test
  fun `a target says its environment, and its components where the exchange is split`() {
    assertThat(ProviderTarget("valr", ProviderEnvironment.PROD).toString())
        .isEqualTo("environment prod")
    assertThat(
            ProviderTarget("binance", ProviderEnvironment.DEMO, listOf("usdm", "coinm")).toString())
        .isEqualTo("environment demo, components usdm, coinm")
  }
}
