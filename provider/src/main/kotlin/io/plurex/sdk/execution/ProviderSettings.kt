package io.plurex.sdk.execution

/**
 * The settings of one provider plugin, read from the environment of the gateway that loads it. Each
 * setting is the variable `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`, with the provider's ID and the
 * setting's name in upper case and each character that is not a letter or digit replaced by an
 * underscore: the setting `spot rest url` of the provider `binance` is
 * `PLUREX_PROVIDER_BINANCE_SPOT_REST_URL`.
 *
 * A plugin reads its settings when it is created. A setting that is not set or is blank is absent,
 * and with nothing set, a plugin connects to its exchange's production environment. Every plugin
 * has the setting `env`, which says which of its exchange's environments it connects to
 * ([ProviderEnvironment]). No secret is a setting: a key comes with each call.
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
 * The kinds of environment an exchange has. An environment's kind is decided by what its funds are
 * and where its prices come from, not by the name the exchange gives it.
 */
enum class ProviderEnvironment {
  /** Real funds. */
  PROD,
  /** Pretend funds on a separate exchange, with its own books and maybe its own rules. */
  TEST,
  /** Pretend funds with production's prices, books and rules. */
  DEMO;

  /** How the setting `env` names this environment. */
  val setting: String
    get() = name.lowercase()

  companion object {
    /** The setting every provider plugin reads its environment from. */
    const val SETTING = "env"

    /**
     * The environment that the setting `env` names, out of those [exchange] has, or [PROD] when the
     * setting is absent. Throws on a value that names no environment, or one the exchange does not
     * have, listing the ones there are, so that a gateway never starts in an environment it was not
     * told to use.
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
 * Where a provider plugin is pointed: which of its exchange's environments it connects to and, when
 * the exchange is split into components, which components it covers. Each component is a surface, a
 * key or an account of its own. [components] is empty for an exchange with no such split.
 */
data class ProviderTarget(
    val providerId: String,
    val environment: ProviderEnvironment,
    val components: List<String> = emptyList(),
) {
  /** This target as a gateway prints it at start, and as the name a run gives its report. */
  override fun toString(): String =
      "environment ${environment.setting}" +
          if (components.isEmpty()) "" else ", components ${components.joinToString()}"
}

/**
 * A source of hosts or of venues implements this as well when it reaches an exchange that has
 * environments. It says where the source is pointed, and a gateway prints that at start, so that
 * nobody mistakes a demo account for a real one.
 */
interface ProviderTargeted {
  val target: ProviderTarget
}
