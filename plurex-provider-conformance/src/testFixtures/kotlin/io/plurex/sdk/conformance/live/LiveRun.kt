package io.plurex.sdk.conformance.live

import io.plurex.sdk.conformance.Check
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.ConformanceReport
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.instrumentNamed
import io.plurex.sdk.execution.marketOrderId
import io.plurex.sdk.execution.name
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The environment, as a run reads it: a variable's value, or null when it is not set. */
typealias Environment = (String) -> String?

/** A variable's value, or null when it is not set or is blank. */
fun Environment.text(name: String): String? = this(name)?.trim()?.takeIf { it.isNotEmpty() }

/** A variable that is `true` or `false`, or [default] when it is not set. Anything else fails. */
fun Environment.flag(name: String, default: Boolean): Boolean =
    when (val value = text(name)?.lowercase()) {
      null -> default
      "true" -> true
      "false" -> false
      else -> throw IllegalArgumentException("$name is '$value': it is true or false")
    }

/** A variable that is a whole number of at least [least], or null when it is not set. */
fun Environment.wholeNumber(name: String, least: Long): Long? {
  val value = text(name) ?: return null
  val number = value.toLongOrNull()
  require(number != null && number >= least) {
    "$name is '$value': it is a whole number of at least $least"
  }
  return number
}

/**
 * What a run against a real exchange is told by the environment, beside its host's own credential.
 * Nothing set is the careful run: no order may trade, the suite picks the markets, every scope is
 * run, the account is taken to be the run's alone, and it may hold no position.
 */
data class LiveRun(
    val allowOrdersToTrade: Boolean = false,
    /** The markets to check in; empty leaves the suite to pick them. */
    val markets: List<Instrument> = emptyList(),
    val scopes: Set<CheckScope> = CheckScope.entries.toSet(),
    val exclusiveAccount: Boolean = true,
    val allowOpenPositions: Boolean = false,
    val patience: Duration = DEFAULTS.patience,
    val pause: Duration = DEFAULTS.pause,
    /** The kinds of instrument a market is picked for; null leaves them as the suite has them. */
    val instrumentTypes: Set<InstrumentType>? = null,
) {
  /** The checks of the scopes asked for. */
  fun select(check: Check): Boolean = check.scope in scopes

  /**
   * The suite's configuration for this run on [host]. A market that was named is read from the
   * host, and one the host does not list fails here, before anything is done on the account.
   */
  suspend fun config(
      host: ExecutionHost,
      badCredential: Credential?,
      missingOrderId: String?,
  ): ConformanceConfig {
    val listed =
        markets.map { instrument ->
          try {
            host.getMarket(instrument)
          } catch (e: ExecutionHostException) {
            throw IllegalArgumentException(
                "$MARKETS names ${instrument.name()}, which ${host.host.id} lists no market of: " +
                    "${e.error.code}",
                e)
          }
        }
    return ConformanceConfig(
        markets = listed,
        instrumentTypes = instrumentTypes ?: DEFAULTS.instrumentTypes,
        allowOrdersToTrade = allowOrdersToTrade,
        exclusiveAccount = exclusiveAccount,
        allowOpenPositions = allowOpenPositions,
        badCredential = badCredential,
        missingOrderId = missingOrderId,
        patience = patience,
        // A stream is given at least as long as a read is.
        streamPatience = maxOf(DEFAULTS.streamPatience, patience),
        pause = pause,
    )
  }

  companion object {
    const val TRADE = "PLUREX_CONFORMANCE_TRADE"
    const val MARKETS = "PLUREX_CONFORMANCE_MARKETS"
    const val SCOPES = "PLUREX_CONFORMANCE_SCOPES"
    const val EXCLUSIVE = "PLUREX_CONFORMANCE_EXCLUSIVE"
    const val ALLOW_POSITIONS = "PLUREX_CONFORMANCE_ALLOW_POSITIONS"
    const val PATIENCE_SECONDS = "PLUREX_CONFORMANCE_PATIENCE_SECONDS"
    const val PAUSE_MILLIS = "PLUREX_CONFORMANCE_PAUSE_MILLIS"

    /** The suite's own defaults, which a variable that is not set leaves as they are. */
    private val DEFAULTS = ConformanceConfig()

    /** The run [env] asks for. A value that cannot be read fails, naming its variable. */
    fun from(env: Environment): LiveRun =
        LiveRun(
            allowOrdersToTrade = env.flag(TRADE, false),
            markets =
                env.list(MARKETS).map { name ->
                  instrumentNamed(name)
                      ?: throw IllegalArgumentException(
                          "$MARKETS names '$name', which is not an instrument's name: " +
                              "it is BASE-QUOTE-TYPE, as in BTC-USDT-SPOT or BTC-USDT-PERP")
                },
            scopes =
                env.list(SCOPES)
                    .map { name ->
                      CheckScope.entries.find { it.name.equals(name, ignoreCase = true) }
                          ?: throw IllegalArgumentException(
                              "$SCOPES names '$name', which is not one of " +
                                  CheckScope.entries.joinToString())
                    }
                    .toSet()
                    .ifEmpty { CheckScope.entries.toSet() },
            exclusiveAccount = env.flag(EXCLUSIVE, true),
            allowOpenPositions = env.flag(ALLOW_POSITIONS, false),
            patience = env.wholeNumber(PATIENCE_SECONDS, least = 1)?.seconds ?: DEFAULTS.patience,
            pause = env.wholeNumber(PAUSE_MILLIS, least = 0)?.milliseconds ?: DEFAULTS.pause,
        )

    private fun Environment.list(name: String): List<String> =
        text(name)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
  }
}

/**
 * The credential no account holds that a run gives the suite: [key] and [secret], each as the
 * exchange forms one, unless the environment gives another in [keyVariable] or [secretVariable]. It
 * may not be the key the run itself trades with, which would place the suite's orders for real.
 */
fun Environment.badCredential(
    providerId: String,
    keyVariable: String,
    secretVariable: String,
    key: String,
    secret: String,
    account: Credential,
): Credential.ApiKey {
  val bad = Credential.ApiKey(providerId, text(keyVariable) ?: key, text(secretVariable) ?: secret)
  require(bad.key != account.key) {
    "$keyVariable is the key of the account under test: it is to be a key no account holds"
  }
  return bad
}

/**
 * The ID of an order the host has never held that a run gives the suite: [default], unless the
 * environment gives another in [variable]. It is held to reading as an ID of a market's order.
 */
fun Environment.missingOrderId(variable: String, default: String): String {
  val id = text(variable) ?: default
  require(marketOrderId(id) != null) {
    "$variable is '$id': it is a market's name, then the exchange's own ID, as in $default"
  }
  return id
}

/** Where a run's report is written, under the directory the tests run in: the module's own. */
val REPORTS: Path = Path.of("build", "reports", "conformance")

/** Prints the report, writes it to [directory] as `<host>.txt`, and says where it was written. */
fun ConformanceReport.publish(directory: Path = REPORTS): Path {
  val text = format()
  println(text)
  Files.createDirectories(directory)
  val file = directory.resolve("$hostId.txt")
  Files.writeString(file, text)
  println("The report is at ${file.toAbsolutePath()}")
  return file
}

/** Fails, naming each check and each fixture that failed, unless the host conforms. */
fun ConformanceReport.requireConforms(reportAt: Path? = null) {
  if (conforms) return
  val checks = failed.map { it.check.name }
  val fixtures = this.fixtures.filter { it.failed }.map { "${it.name} (${it.outcome})" }
  throw AssertionError(
      buildString {
        append("$hostId does not conform.")
        if (checks.isNotEmpty())
            append(" Failed checks (${checks.size}): ${checks.joinToString("; ")}.")
        if (fixtures.isNotEmpty())
            append(" Failed fixtures (${fixtures.size}): ${fixtures.joinToString("; ")}.")
        reportAt?.let { append(" The report is at ${it.toAbsolutePath()}") }
      })
}
