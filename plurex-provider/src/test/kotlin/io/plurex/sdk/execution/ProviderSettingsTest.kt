package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import org.junit.jupiter.api.Test

class ProviderSettingsTest {
  private val environment =
      mapOf(
          "PLUREX_PROVIDER_BINANCE_SPOT_REST_URL" to " https://testnet.binance.vision ",
          "PLUREX_PROVIDER_BINANCE_PRODUCTS" to "  ",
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
    assertThat(settings["products"]).isNull()
  }
}
