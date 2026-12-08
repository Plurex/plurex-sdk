package io.plurex.sdk.conformance.live

import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.ConformancePlan
import io.plurex.sdk.conformance.ConformanceReport
import io.plurex.sdk.conformance.Slice
import io.plurex.sdk.conformance.SliceRecord
import io.plurex.sdk.conformance.SliceTarget
import io.plurex.sdk.conformance.SliceVerdict
import io.plurex.sdk.conformance.VenueCheckScope
import io.plurex.sdk.conformance.VenueConformanceReport
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.ProviderTarget
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlinx.coroutines.runBlocking

/**
 * One slice, set up to be run: the environment variables the provider plugin reads its settings
 * from, which name the slice's exchange environment and components as a gateway's would, and the
 * key for that environment.
 */
class SliceSetUp(
    val slice: Slice,
    /**
     * The process's environment variables, on top of those in the environment's keys file, with the
     * slice's settings.
     */
    val env: Environment,
    val settings: ProviderSettings,
    /** The key the run uses; null for a venue that takes none. */
    val credential: Credential.ApiKey?,
)

/**
 * How a provider plugin is checked against its real exchange: its plan of slices, and the code that
 * turns a set-up slice into a run of the suite on the plugin's own host and venue.
 */
class ProviderConformance(
    val plan: ConformancePlan,
    /** Whether the venue is called with the key, as it is when it takes a credential. */
    val venueTakesKey: Boolean = false,
    /**
     * The keys its slices are run with, by environment. Its part of each environment's keys file is
     * written from them, and a slice's key is looked up through them.
     */
    val keys: List<ProviderKeys>,
    val host: suspend (SliceSetUp, LiveRun) -> ConformanceReport,
    val venue: suspend (SliceSetUp, VenueLiveRun) -> VenueConformanceReport,
) {
  init {
    // A slice that takes a key is of an environment the provider says it has a key in.
    plan.slices
        .filter { it.target == SliceTarget.HOST || venueTakesKey }
        .forEach { slice ->
          require(keys.any { it.environment == slice.environment }) {
            "${slice.name} needs a key, but ${plan.providerId} lists no steps for " +
                "getting one on " +
                slice.environment.setting
          }
        }
  }
}

/**
 * Runs a provider plugin's slices, its planned runs of the suite, against its real exchange, as the
 * Gradle entry `conformance` asks:
 * - `-Pslice=<name>` runs one slice, and fails when its key is missing;
 * - `-Penv=<prod|test|demo>` runs every slice of that environment whose key is set, and says which
 *   slices it left out and why;
 * - with neither, it prints the plan with the last result of each slice, and runs nothing.
 *
 * A slice states its environment, its components, whether orders trade, its kinds of instrument and
 * its scopes. So nothing defaults to production, and nothing trades unless the slice says so. The
 * keys are read from the file for the slice's environment, `conformance.<env>.env` at the
 * repository's root, which the Gradle entry `bootstrapConformance` makes. A variable the process
 * already has is not overwritten, so a build server can supply the same variables itself. That file
 * may also hold the run settings below.
 *
 * Each run writes the slice's verdict, then the suite's report, to
 * `build/reports/conformance/<slice>.txt`. It writes its result to `conformance/<slice>.tsv` in the
 * module; that file is committed, and the plan reads a slice's last result from it. The run fails
 * when a slice does not pass: when a check failed, or was skipped and the slice does not accept
 * that skip.
 *
 * The run settings, each optional, for a host's slice:
 * - `PLUREX_CONFORMANCE_EXCLUSIVE`: `false` says the account is shared. The run then cancels only
 *   the orders it placed, and skips the checks of commands that cancel every order; a slice does
 *   not accept those skips unless it says so. The default, `true`, cancels every open order on the
 *   account before, during and after the checks.
 * - `PLUREX_CONFORMANCE_MARKETS`: the markets to check in, by name and separated by commas, as in
 *   `BTC-USDT-SPOT,BTC-USDT-PERP`, used when the slice names none. By default the suite picks one
 *   market for each of the slice's kinds of instrument that the account's balances can trade in.
 * - `PLUREX_CONFORMANCE_SCOPES`: which of the slice's scopes to run. A run narrowed this way is
 *   written to `<slice>-narrowed.txt` and is not kept as the slice's result.
 * - `PLUREX_CONFORMANCE_ALLOW_POSITIONS`: `true` lets the run start on an account that holds a
 *   position. The default, `false`, refuses to.
 * - `PLUREX_CONFORMANCE_PATIENCE_SECONDS`: how long a check waits for the exchange to show what it
 *   was asked to do. The default is the suite's: 5 seconds. A stream is given this long or 30
 *   seconds, whichever is longer.
 * - `PLUREX_CONFORMANCE_PAUSE_MILLIS`: how long the run waits between checks. The default is 0.
 * - `PLUREX_CONFORMANCE_TRADE` is not read: the slice sets it.
 *
 * For a venue's slice: `PLUREX_VENUE_CONFORMANCE_MARKETS`, `_SCOPES`, `_PATIENCE_SECONDS` and
 * `_PAUSE_MILLIS`, which work the same way, and `_QUIET_SECONDS`, how long to wait for an update on
 * a stream that has reset (default 30).
 */
object SliceRuns {
  /** Set only by the Gradle entry; a build without it runs nothing against an exchange. */
  const val RUN = "PLUREX_CONFORMANCE_RUN"
  /** The value of [RUN] that makes the keys files and runs no slice. */
  const val BOOTSTRAP = "bootstrap"
  const val SLICE = "PLUREX_CONFORMANCE_SLICE"
  const val ENV = "PLUREX_CONFORMANCE_ENV"
  /** The directory the keys files are in: the repository's root. */
  const val ROOT = "PLUREX_CONFORMANCE_ROOT"

  fun run(
      provider: ProviderConformance,
      process: Environment = System::getenv,
      reports: Path = REPORTS,
      say: (String) -> Unit = ::println,
      today: String = LocalDate.now().toString(),
      records: Path = if (reports == REPORTS) RECORDS else reports,
  ) {
    val plan = provider.plan
    // A run made from a module's directory has the repository's root above it.
    val root = Path.of(process.text(ROOT) ?: "..")
    if (process.text(RUN) == BOOTSTRAP) {
      bootstrapKeysFiles(root, plan.providerId, provider.keys, say)
      return
    }
    val named = process.text(SLICE)
    val environment = process.text(ENV)?.lowercase()
    require(named == null || environment == null) {
      "Run either one slice (-Pslice) or an environment's slices (-Penv), not both"
    }
    if (named == null && environment == null) {
      val text =
          plan.markdown(records(plan, records)) +
              provider.keys.joinToString("") { "\n" + it.markdown(plan.providerId) + "\n" }
      Files.createDirectories(reports)
      val file = reports.resolve("plan.md")
      Files.writeString(file, text)
      say(text)
      say(
          "The plan is at ${file.toAbsolutePath()}. Nothing was run: name a slice " +
              "(-Pslice) or an environment (-Penv)")
      return
    }
    val slices =
        if (named != null) listOf(plan.slice(named))
        else {
          val of =
              ProviderEnvironment.entries.firstOrNull { it.setting == environment }
                  ?: throw IllegalArgumentException(
                      "$ENV is '$environment': it must be one of " +
                          ProviderEnvironment.entries.joinToString { it.setting })
          plan.slices
              .filter { it.environment == of }
              .also { found ->
                require(found.isNotEmpty()) {
                  "${plan.providerId} has no slice on $environment. It has slices on " +
                      plan.slices.map { it.environment.setting }.distinct().joinToString()
                }
              }
        }

    val verdicts = mutableListOf<SliceVerdict>()
    val leftOut = mutableListOf<String>()
    for (slice in slices) {
      val setUp =
          try {
            setUp(plan.providerId, slice, provider.venueTakesKey, process, root)
          } catch (e: IllegalArgumentException) {
            // One slice asked for by name is the run: without its key there is none.
            if (named != null) throw e
            leftOut += "${slice.name}: ${e.message}"
            continue
          }
      say("Running the slice ${slice.name}")
      verdicts += run(provider, setUp, reports, records, say, today)
    }
    leftOut.forEach { say("Left out  $it") }
    verdicts.forEach { say("slice ${it.slice.name}: ${it.summary}") }
    val failing = verdicts.filter { !it.passes }
    if (failing.isNotEmpty())
        throw AssertionError(failing.joinToString("\n") { it.format().trim() })
    require(verdicts.isNotEmpty()) {
      "No slice of ${plan.providerId} on $environment could be run:\n" + leftOut.joinToString("\n")
    }
  }

  /**
   * The slice with its environment's keys and the settings that point the provider plugin at it.
   */
  internal fun setUp(
      providerId: String,
      slice: Slice,
      venueTakesKey: Boolean,
      process: Environment,
      root: Path,
  ): SliceSetUp {
    val target = ProviderTarget(providerId, slice.environment, slice.components)
    val file = root.resolve(keysFileName(slice.environment))
    val kept = readKeysFile(file)
    val naming = ProviderSettings(providerId) { null }
    val says =
        mapOf(
            naming.variable(ProviderEnvironment.SETTING) to slice.environment.setting,
            naming.variable("components") to slice.components.joinToString(","),
            LiveRun.TRADE to slice.trade.toString())
    // What the slice states is not the environment's to change; the process's own is over the file.
    val env: Environment = { name -> says[name] ?: process.text(name) ?: kept[name] }
    val credential =
        if (slice.target == SliceTarget.HOST || venueTakesKey)
            env.conformanceCredential(target, file)
        else null
    return SliceSetUp(slice, env, ProviderSettings(providerId, env), credential)
  }

  private fun run(
      provider: ProviderConformance,
      setUp: SliceSetUp,
      reports: Path,
      records: Path,
      say: (String) -> Unit,
      today: String,
  ): SliceVerdict {
    val slice = setUp.slice
    val (verdict, report, narrowed) =
        when (slice.target) {
          SliceTarget.HOST -> {
            val asked = LiveRun.from(setUp.env)
            val scopes = asked.scopes.filter { it.name in slice.scopes }.toSet()
            val run =
                asked.copy(
                    allowOrdersToTrade = slice.trade,
                    markets = slice.markets.ifEmpty { asked.markets },
                    scopes = scopes,
                    instrumentTypes = slice.instrumentTypes)
            val report = runBlocking { provider.host(setUp, run) }
            val whole = scopes.size == CheckScope.entries.count { it.name in slice.scopes }
            Triple(slice.judge(report), report.format(), !whole)
          }
          SliceTarget.VENUE -> {
            val asked = VenueLiveRun.from(setUp.env)
            val scopes = asked.scopes.filter { it.name in slice.scopes }.toSet()
            val run =
                asked.copy(
                    markets = slice.markets.ifEmpty { asked.markets },
                    scopes = scopes,
                    instrumentTypes = slice.instrumentTypes)
            val report = runBlocking { provider.venue(setUp, run) }
            val whole = scopes.size == VenueCheckScope.entries.count { it.name in slice.scopes }
            Triple(slice.judge(report), report.format(), !whole)
          }
        }
    val text = verdict.format() + "\n" + report
    say(text)
    Files.createDirectories(reports)
    val file = reports.resolve(if (narrowed) "${slice.name}-narrowed.txt" else "${slice.name}.txt")
    Files.writeString(file, text)
    // A run of fewer scopes than the slice has is not the slice's result.
    if (narrowed)
        say(
            "This run covered only some of the slice's scopes, so it does not replace " +
                "the slice's last result")
    else {
      Files.createDirectories(records)
      Files.writeString(
          records.resolve("${slice.name}.tsv"), SliceRecord.of(verdict, today).encode())
    }
    say("The report is at ${file.toAbsolutePath()}")
    return verdict
  }

  /**
   * Where a slice's last result is kept: `conformance/<slice>.tsv`, under the directory the tests
   * run in, which is the module's own. The file is committed, so the plan shows the same on every
   * checkout. It holds each check's ID and its outcome, and nothing about the account.
   */
  val RECORDS: Path = Path.of("conformance")

  /**
   * The last record of each slice of [plan] that has one in [reports], keyed by the slice's name.
   */
  fun records(plan: ConformancePlan, reports: Path = RECORDS): Map<String, SliceRecord> =
      plan.slices
          .mapNotNull { slice ->
            val file = reports.resolve("${slice.name}.tsv")
            if (Files.isRegularFile(file)) SliceRecord.decode(Files.readString(file)) else null
          }
          .associateBy { it.slice }
}
