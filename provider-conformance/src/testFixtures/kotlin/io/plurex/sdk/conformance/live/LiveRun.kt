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

/** Reads an environment variable: returns its value, or null when it is not set. */
typealias Environment = (String) -> String?

/** A variable's value, or null when it is not set or is blank. */
fun Environment.text(name: String): String? = this(name)?.trim()?.takeIf { it.isNotEmpty() }

/** A variable that is `true` or `false`, or [default] when it is not set. Anything else fails. */
fun Environment.flag(name: String, default: Boolean): Boolean =
    when (val value = text(name)?.lowercase()) {
      null -> default
      "true" -> true
      "false" -> false
      else -> throw IllegalArgumentException("$name is '$value': it must be true or false")
    }

/** A variable that is a whole number of at least [least], or null when it is not set. */
fun Environment.wholeNumber(name: String, least: Long): Long? {
  val value = text(name) ?: return null
  val number = value.toLongOrNull()
  require(number != null && number >= least) {
    "$name is '$value': it must be a whole number of at least $least"
  }
  return number
}

/**
 * The settings of a host's run against a real exchange, read from the environment. The host's
 * credential is not one of them. With nothing set, the run is a careful one. No order may trade,
 * and the run does not start on an account that holds a position. The suite picks the markets and
 * runs every scope, and the run assumes that nobody else uses the account.
 */
data class LiveRun(
    val allowOrdersToTrade: Boolean = false,
    /** The markets to check in. If empty, the suite picks them. */
    val markets: List<Instrument> = emptyList(),
    val scopes: Set<CheckScope> = CheckScope.entries.toSet(),
    val exclusiveAccount: Boolean = true,
    val allowOpenPositions: Boolean = false,
    val patience: Duration = DEFAULTS.patience,
    val pause: Duration = DEFAULTS.pause,
    /** The kinds of instrument to pick a market for. Null uses the suite's default. */
    val instrumentTypes: Set<InstrumentType>? = null,
) {
  /** Whether the check is in one of the scopes to run. */
  fun select(check: Check): Boolean = check.scope in scopes

  /**
   * The suite's configuration for this run on [host]. Each named market is read from the host. If
   * the host does not list one of them, this fails before anything is done on the account.
   */
  suspend fun config(
      host: ExecutionHost,
      badCredential: Credential?,
      missingOrderId: String?,
  ): ConformanceConfig {
    // A host has no markets until it is asked to load them.
    if (markets.isNotEmpty()) host.refreshMarkets(Duration.INFINITE)
    val listed =
        markets.map { instrument ->
          try {
            host.getMarket(instrument)
          } catch (e: ExecutionHostException) {
            throw IllegalArgumentException(
                "$MARKETS names ${instrument.name()}, but ${host.host.id} lists no market " +
                    "for it: ${e.error.code}",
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
        // Wait for a stream for at least as long as for a read.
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

    /** The suite's defaults, used for each variable that is not set. */
    private val DEFAULTS = ConformanceConfig()

    /**
     * Reads the run's settings from [env]. A value that cannot be read fails, and the error names
     * its variable.
     */
    fun from(env: Environment): LiveRun =
        LiveRun(
            allowOrdersToTrade = env.flag(TRADE, false),
            markets =
                env.list(MARKETS).map { name ->
                  instrumentNamed(name)
                      ?: throw IllegalArgumentException(
                          "$MARKETS names '$name', which is not an instrument name: the form is " +
                              "BASE-QUOTE-TYPE, as in BTC-USDT-SPOT or BTC-USDT-PERP")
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
 * The credential, which belongs to no account, that a run gives the suite as a bad one. It uses
 * [key] and [secret], which have the format of the exchange's own, unless the environment sets
 * [keyVariable] or [secretVariable]. It must not be the key of [account], because the suite's
 * orders would then really be placed.
 */
fun Environment.badCredential(
    providerId: String,
    keyVariable: String,
    secretVariable: String,
    key: String,
    secret: String,
    account: Credential.ApiKey,
): Credential.ApiKey {
  val bad = Credential.ApiKey(providerId, text(keyVariable) ?: key, text(secretVariable) ?: secret)
  require(bad.key != account.key) {
    "$keyVariable is the key of the account under test: it must be a key that no account has"
  }
  return bad
}

/**
 * The ID of an order that the host has never had, which a run gives the suite. It is [default],
 * unless the environment sets [variable]. It must still have the format of an order ID in a market.
 */
fun Environment.missingOrderId(variable: String, default: String): String {
  val id = text(variable) ?: default
  require(marketOrderId(id) != null) {
    "$variable is '$id': it must be a market name, then the exchange's own order " +
        "ID, as in $default"
  }
  return id
}

/**
 * The directory for a run's report, relative to the directory that the tests run in, which is the
 * module's own.
 */
val REPORTS: Path = Path.of("build", "reports", "conformance")

/** Prints the report, writes it to `<host>.txt` in [directory], and prints where it was written. */
fun ConformanceReport.publish(directory: Path = REPORTS): Path {
  val text = format()
  println(text)
  Files.createDirectories(directory)
  val file = directory.resolve("$hostId.txt")
  Files.writeString(file, text)
  println("The report is at ${file.toAbsolutePath()}")
  return file
}

/**
 * Fails unless the host conforms. The error names each check and each fixture that failed, and says
 * when the run was not a full one.
 */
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
        notFull?.let { append(" It was $it.") }
        reportAt?.let { append(" The report is at ${it.toAbsolutePath()}") }
      })
}
