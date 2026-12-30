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

/**
 * The environment variables, as a run reads them: a variable's value, or null when it is not set.
 */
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
 * The settings a run against a real exchange reads from the environment, apart from its host's own
 * credential. With nothing set, the run is the careful one: no order may trade, the suite picks the
 * markets, every scope is run, the account is taken to be the run's alone, and it may hold no
 * position.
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
   * The suite's configuration for this run on [host]. Each named market is read from the host; a
   * market the host does not list fails here, before anything is done on the account.
   */
  suspend fun config(
      host: ExecutionHost,
      badCredential: Credential?,
      missingOrderId: String?,
  ): ConformanceConfig {
    // A host has no markets to read until it is asked to load them.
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
 * The credential, held by no account, that a run gives the suite as a bad one: [key] and [secret],
 * each shaped as the exchange shapes one, unless the environment gives another in [keyVariable] or
 * [secretVariable]. It must not be the key the run trades with, or the suite's orders would be
 * placed for real.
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
    "$keyVariable is the key of the account under test: it must be a key that no " + "account has"
  }
  return bad
}

/**
 * The ID of an order the host has never held, which a run gives the suite: [default], unless the
 * environment gives another in [variable]. It must still read as the ID of an order in a market.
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
 * Where a run's report is written, under the directory the tests run in, which is the module's own.
 */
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
