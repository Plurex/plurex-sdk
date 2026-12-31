package io.plurex.sdk.execution

/**
 * The settings of one provider plugin. Each setting is read from the variable
 * `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`. The provider's ID and the setting's name are in upper
 * case there, and each character that is not a letter or digit is replaced by an underscore. For
 * example, the setting `spot rest url` of the provider `binance` is
 * `PLUREX_PROVIDER_BINANCE_SPOT_REST_URL`.
 *
 * The code that makes the plugin decides where the variables are read from, by passing [variables].
 * A gateway passes `System::getenv`, to read its own environment. Another program can pass the
 * `get` of a map.
 *
 * A plugin reads its settings when it is created. A setting that is not set, or is blank, counts as
 * absent. With no settings at all, a plugin connects to its exchange's production environment.
 * Every plugin has the setting `env`, which says which of its exchange's environments it connects
 * to ([ProviderEnvironment]). A secret is never a setting, because a key comes with each call.
 */
class ProviderSettings(
    private val providerId: String,
    private val variables: (String) -> String?,
) {
  /** The name of the variable that the setting [name] is read from. */
  fun variable(name: String): String = "PLUREX_PROVIDER_${upper(providerId)}_${upper(name)}"

  /** The value of the setting [name], or null when it is not set or is blank. */
  operator fun get(name: String): String? =
      variables(variable(name))?.trim()?.takeIf { it.isNotEmpty() }

  private fun upper(words: String): String =
      words.uppercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
}

/**
 * The kinds of environment an exchange has. The kind is decided by whether the funds are real and
 * where the prices come from, not by the name the exchange gives the environment.
 */
enum class ProviderEnvironment {
  /** Real funds. */
  PROD,
  /** Pretend funds on a separate exchange, which has its own books and can have its own rules. */
  TEST,
  /** Pretend funds with production's prices, books and rules. */
  DEMO;

  /** The value of the setting `env` that selects this environment. */
  val setting: String
    get() = name.lowercase()

  companion object {
    /** The name of the setting that every provider plugin reads its environment from. */
    const val SETTING = "env"

    /**
     * The environment that the setting `env` selects, or [PROD] when the setting is absent. [has]
     * lists the environments that [exchange] has. Throws when the value names no environment, or
     * one the exchange does not have, and lists the valid ones. This way, a gateway never starts in
     * an environment it was not told to use.
     */
    fun from(
        settings: ProviderSettings,
        exchange: String,
        has: Set<ProviderEnvironment>,
    ): ProviderEnvironment {
      val named = settings[SETTING]?.lowercase() ?: return PROD
      val environment =
          entries.firstOrNull { it.setting == named }
              ?: throw IllegalArgumentException(
                  "${settings.variable(SETTING)} is '$named': it must be one of " +
                      entries.joinToString { it.setting })
      require(environment in has) {
        "${settings.variable(SETTING)} is '$named': $exchange has no ${environment.setting} " +
            "environment. It has " +
            entries.filter { it in has }.joinToString { it.setting }
      }
      return environment
    }
  }
}

/**
 * What a provider plugin connects to: one of its exchange's environments and, if the exchange is
 * split into components, the components that the plugin covers. Each component has its own surface,
 * key or account. [components] is empty for an exchange with no such split.
 */
data class ProviderTarget(
    val providerId: String,
    val environment: ProviderEnvironment,
    val components: List<String> = emptyList(),
) {
  /**
   * The text that a gateway prints for this target when it starts, and that names it in the report
   * of a conformance run.
   */
  override fun toString(): String =
      "environment ${environment.setting}" +
          if (components.isEmpty()) "" else ", components ${components.joinToString()}"
}
