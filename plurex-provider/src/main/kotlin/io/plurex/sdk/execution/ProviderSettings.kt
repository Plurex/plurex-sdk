package io.plurex.sdk.execution

/**
 * The settings of one provider's plugin, read from the environment of the gateway that loads it. A
 * setting is the variable `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`, with the provider's ID and the
 * setting's name in upper case and whatever is not a letter or a digit as an underscore: the
 * setting `spot rest url` of the provider `binance` is `PLUREX_PROVIDER_BINANCE_SPOT_REST_URL`.
 *
 * A provider reads its settings when it is made, and one that is not set or is blank is absent:
 * with nothing set, a provider reaches its exchange's production. It is how a provider is pointed
 * at an exchange's test environment, by the base URLs it calls. No secret is a setting: a key comes
 * with each call.
 */
class ProviderSettings(
    private val providerId: String,
    private val environment: (String) -> String? = System::getenv,
) {
  /** The environment variable the setting [name] is read from. */
  fun variable(name: String): String = "PLUREX_PROVIDER_${upper(providerId)}_${upper(name)}"

  /** The setting [name], or null where it is not set or is blank. */
  operator fun get(name: String): String? =
      environment(variable(name))?.trim()?.takeIf { it.isNotEmpty() }

  private fun upper(words: String): String =
      words.uppercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
}
