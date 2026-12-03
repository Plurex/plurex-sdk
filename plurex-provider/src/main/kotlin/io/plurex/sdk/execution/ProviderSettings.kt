package io.plurex.sdk.execution

/**
 * The settings of one provider's plugin, read from the environment of the gateway that loads it. A
 * setting is the variable `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`, with the provider's ID and the
 * setting's name in upper case and whatever is not a letter or a digit as an underscore: the
 * setting `spot rest url` of the provider `binance` is `PLUREX_PROVIDER_BINANCE_SPOT_REST_URL`.
 *
 * A provider reads its settings when it is made, and one that is not set or is blank is absent:
 * with nothing set, a provider reaches its exchange's production. The setting `env` is every
 * provider's, and says which of its exchange's environments it reaches ([ProviderEnvironment]). No
 * secret is a setting: a key comes with each call.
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

/**
 * The kinds of environment an exchange has. The exchange's own name for one does not decide its
 * kind: what its funds are and where its prices come from does.
 */
enum class ProviderEnvironment {
  /** Real funds. */
  PROD,
  /** Pretend funds on an exchange apart, with books and maybe rules of its own. */
  TEST,
  /** Pretend funds with production's prices, books and rules. */
  DEMO;

  /** The environment as the setting `env` names it. */
  val setting: String
    get() = name.lowercase()

  companion object {
    /** The setting every provider reads its environment from. */
    const val SETTING = "env"

    /**
     * The environment the setting `env` names, of those [exchange] has: [PROD] where it is absent.
     * Throws on a value that names no environment and on one the exchange does not have, saying
     * what there is, so that a gateway never starts somewhere other than it was told to.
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
                  "${settings.variable(SETTING)} is '$named': it is one of " +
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
 * Where a provider is pointed: the environment of its exchange it reaches and, for an exchange that
 * is split into components, each a surface, a key or an account of its own, the components it is
 * of. [components] is empty for an exchange with no such split.
 */
data class ProviderTarget(
    val providerId: String,
    val environment: ProviderEnvironment,
    val components: List<String> = emptyList(),
) {
  /** As a gateway prints it at start, and a run names its report. */
  override fun toString(): String =
      "environment ${environment.setting}" +
          if (components.isEmpty()) "" else ", components ${components.joinToString()}"
}

/**
 * What a source of hosts or of venues is as well when it reaches an exchange that has environments:
 * it says where it is pointed, and a gateway prints that at start, so that nobody takes a demo
 * account for a real one.
 */
interface ProviderTargeted {
  val target: ProviderTarget
}
