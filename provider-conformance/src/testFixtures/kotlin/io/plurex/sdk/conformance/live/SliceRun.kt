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
 * One slice that is ready to run. It has the key for the slice's environment, and the environment
 * variables that the provider plugin reads its settings from. Those name the exchange environment
 * and components of the slice, in the same way as a gateway's settings do.
 */
class SliceSetUp(
    val slice: Slice,
    /**
     * The variables of the process and those in the environment's keys file, with the slice's
     * settings. The slice's settings come first, then the process's variables, then the file.
     */
    val env: Environment,
    val settings: ProviderSettings,
    /** The key the run uses. Null for a venue that takes none. */
    val credential: Credential.ApiKey?,
)

/**
 * How a provider plugin is checked against its real exchange. It has the plugin's plan of slices,
 * and the code that runs the suite on the plugin's own host and venue for one slice.
 */
class ProviderConformance(
    val plan: ConformancePlan,
    /** Whether to call the venue with the key. True for a venue that takes a credential. */
    val venueTakesKey: Boolean = false,
    /**
     * The keys that the plugin's slices need, by environment. The plugin's part of each keys file
     * is written from this list, and every environment with a slice that needs a key must be in it.
     */
    val keys: List<ProviderKeys>,
    val host: suspend (SliceSetUp, LiveRun) -> ConformanceReport,
    val venue: suspend (SliceSetUp, VenueLiveRun) -> VenueConformanceReport,
) {
  init {
    // Every slice that needs a key must be on an environment that the provider lists a key for.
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
  /** Set only by the Gradle entry. A build without it runs nothing against an exchange. */
  const val RUN = "PLUREX_CONFORMANCE_RUN"
  /** The value of [RUN] that creates the keys files and runs no slice. */
  const val BOOTSTRAP = "bootstrap"
  const val SLICE = "PLUREX_CONFORMANCE_SLICE"
  const val ENV = "PLUREX_CONFORMANCE_ENV"
  /** The variable for the directory of the keys files, which is the repository's root. */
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
    // A run normally starts in a module's directory, so the repository's root is its parent.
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
            // A slice that was asked for by name cannot be left out, so fail if its key is missing.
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
   * The slice, with its environment's keys and the settings that the provider plugin needs to run
   * it.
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
    // The slice's own settings cannot be overridden. The process's variables override those in the
    // file.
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
    // A run that covers only some of the slice's scopes does not count as the slice's result.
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
   * The directory for each slice's last result, `conformance/<slice>.tsv`. It is relative to the
   * directory that the tests run in, which is the module's own. The files are committed, so the
   * plan shows the same results in every checkout. They hold each check's ID and outcome, and
   * nothing about the account.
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
