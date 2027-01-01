package io.plurex.sdk.conformance.live

import io.plurex.sdk.conformance.VenueCheck
import io.plurex.sdk.conformance.VenueCheckScope
import io.plurex.sdk.conformance.VenueConformanceConfig
import io.plurex.sdk.conformance.VenueConformanceReport
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.instrumentNamed
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The settings of a venue's run against a real exchange, read from the environment. The credential
 * is not one of them. With nothing set, everything is run: the suite picks the markets, runs every
 * scope and uses its own waiting times. A venue's run only reads, so none of these settings is
 * about safety.
 */
data class VenueLiveRun(
    /**
     * Markets to check in. The suite picks a market for each kind of instrument that is not among
     * them.
     */
    val markets: List<Instrument> = emptyList(),
    val scopes: Set<VenueCheckScope> = VenueCheckScope.entries.toSet(),
    val patience: Duration = DEFAULTS.patience,
    /**
     * How long to wait for an update after a stream has sent its reset, before treating the market
     * as quiet.
     */
    val quietPatience: Duration = DEFAULTS.quietPatience,
    val pause: Duration = DEFAULTS.pause,
    /** The kinds of instrument to pick a market for. Null uses the suite's default. */
    val instrumentTypes: Set<InstrumentType>? = null,
) {
  /** Whether the check is in one of the scopes to run. */
  fun select(check: VenueCheck): Boolean = check.scope in scopes

  /** The suite's configuration for this run. */
  fun config(): VenueConformanceConfig =
      VenueConformanceConfig(
          instruments = markets,
          instrumentTypes = instrumentTypes ?: DEFAULTS.instrumentTypes,
          patience = patience,
          // Wait for a stream to open for at least as long as for a refusal.
          streamPatience = maxOf(DEFAULTS.streamPatience, patience),
          quietPatience = quietPatience,
          pause = pause,
      )

  companion object {
    const val MARKETS = "PLUREX_VENUE_CONFORMANCE_MARKETS"
    const val SCOPES = "PLUREX_VENUE_CONFORMANCE_SCOPES"
    const val PATIENCE_SECONDS = "PLUREX_VENUE_CONFORMANCE_PATIENCE_SECONDS"
    const val QUIET_SECONDS = "PLUREX_VENUE_CONFORMANCE_QUIET_SECONDS"
    const val PAUSE_MILLIS = "PLUREX_VENUE_CONFORMANCE_PAUSE_MILLIS"

    /** The suite's defaults, used for each variable that is not set. */
    private val DEFAULTS = VenueConformanceConfig()

    /**
     * Reads the run's settings from [env]. A value that cannot be read fails, and the error names
     * its variable.
     */
    fun from(env: Environment): VenueLiveRun =
        VenueLiveRun(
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
                      VenueCheckScope.entries.find { it.name.equals(name, ignoreCase = true) }
                          ?: throw IllegalArgumentException(
                              "$SCOPES names '$name', which is not one of " +
                                  VenueCheckScope.entries.joinToString())
                    }
                    .toSet()
                    .ifEmpty { VenueCheckScope.entries.toSet() },
            patience = env.wholeNumber(PATIENCE_SECONDS, least = 1)?.seconds ?: DEFAULTS.patience,
            quietPatience =
                env.wholeNumber(QUIET_SECONDS, least = 1)?.seconds ?: DEFAULTS.quietPatience,
            pause = env.wholeNumber(PAUSE_MILLIS, least = 0)?.milliseconds ?: DEFAULTS.pause,
        )

    private fun Environment.list(name: String): List<String> =
        text(name)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
  }
}

/**
 * Prints the report, writes it to `venue-<venue>.txt` in [directory], and prints where it was
 * written. The prefix keeps it apart from the report of a host with the same name.
 */
fun VenueConformanceReport.publish(directory: Path = REPORTS): Path {
  val text = format()
  println(text)
  Files.createDirectories(directory)
  val file = directory.resolve("venue-$venueId.txt")
  Files.writeString(file, text)
  println("The report is at ${file.toAbsolutePath()}")
  return file
}

/**
 * Fails unless the venue conforms. The error names each check that failed and anything that the run
 * could not set up.
 */
fun VenueConformanceReport.requireConforms(reportAt: Path? = null) {
  if (conforms) return
  val checks = failed.map { it.check.name }
  val fixtures = this.fixtures.filter { it.failed }.map { "${it.name} (${it.outcome})" }
  throw AssertionError(
      buildString {
        append("$venueId does not conform.")
        if (checks.isNotEmpty())
            append(" Failed checks (${checks.size}): ${checks.joinToString("; ")}.")
        if (fixtures.isNotEmpty())
            append(" Could not be set up (${fixtures.size}): ${fixtures.joinToString("; ")}.")
        notFull?.let { append(" It was $it.") }
        reportAt?.let { append(" The report is at ${it.toAbsolutePath()}") }
      })
}
