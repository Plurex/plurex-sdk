package io.plurex.sdk.conformance.live

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformancePlan
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.FakeExecutionVenue
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.conformance.Slice
import io.plurex.sdk.conformance.SliceTarget
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.TopOfBookSource
import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.ProviderEnvironment
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Tests the runs that the Gradle entry can ask for, using the in-memory exchanges. */
class SliceRunTest {
  @TempDir lateinit var root: Path

  private val id = FakeExecutionHost.ID
  private val key = "${keyName(id, null)}_KEY"
  private val secret = "${keyName(id, null)}_SECRET"
  private val types = setOf(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)
  private val reports
    get() = root.resolve("reports")

  private val strict =
      Slice("test-host", SliceTarget.HOST, ProviderEnvironment.TEST, instrumentTypes = types)
  private val careful =
      strict
          .accepting(SkipClass.NOT_DECLARED, "not declared")
          .accepting(SkipClass.NOTHING_TO_CHECK, "nothing to try")
          .accepting(SkipClass.TRADING_OFF, "no order trades in this slice")
  private val venue =
      Slice(
              "test-venue",
              SliceTarget.VENUE,
              ProviderEnvironment.TEST,
              instrumentTypes = setOf(InstrumentType.SPOT, InstrumentType.PERP))
          .accepting(SkipClass.NOT_DECLARED, "not declared")
          .accepting(SkipClass.NOTHING_TO_CHECK, "nothing to try")
          .accepting(SkipClass.NOT_GIVEN, "the venue takes no credential")

  private val setUps = mutableListOf<SliceSetUp>()
  private val said = mutableListOf<String>()

  private fun provider(vararg slices: Slice) =
      ProviderConformance(
          ConformancePlan(id, slices.toList()),
          keys =
              listOf(
                  ProviderKeys(
                      ProviderEnvironment.TEST,
                      "Fake, the test network",
                      page = "Open the page.",
                      choose = "Never withdrawal.",
                      funds = "Given.")),
          host = { setUp, run ->
            setUps += setUp
            val host = FakeExecutionHost()
            val config =
                run.config(host, Credential.ApiKey(id, "nobody", "nothing"), "999")
                    .copy(patience = 300.milliseconds, streamPatience = 300.milliseconds)
            Conformance.assess(
                host,
                host.account,
                TopOfBookSource { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) },
                config,
                run::select)
          },
          venue = { setUp, run ->
            setUps += setUp
            val venue = FakeExecutionVenue()
            VenueConformance.assess(
                venue,
                null,
                run.config()
                    .copy(
                        patience = 300.milliseconds,
                        streamPatience = 2000.milliseconds,
                        quietPatience = 100.milliseconds),
                run::select)
          })

  private fun run(provider: ProviderConformance, vararg process: Pair<String, String>) =
      runCatching {
            SliceRuns.run(
                provider,
                (mapOf(SliceRuns.ROOT to root.toString()) + process)::get,
                reports,
                said::add,
                today = "2026-12-03")
          }
          .exceptionOrNull()

  private fun keep(vararg lines: String) =
      Files.writeString(root.resolve("conformance.test.env"), lines.joinToString("\n"))

  @Test
  fun `with no slice and no environment named, the plan is printed and nothing is run`() {
    val failed = run(provider(careful))

    assertThat(failed).isEqualTo(null)
    assertThat(setUps).isEmpty()
    assertThat(said.first()).contains("**Gaps**")
    assertThat(said.first()).contains("| `test-host` | host | TEST | - | off | coverage |\n")
    assertThat(said.first()).contains("\n- `test-host`: Not run\n")
    assertThat(said.first()).contains("Get the key (Fake, the test network):")
    assertThat(Files.readString(reports.resolve("plan.md"))).isEqualTo(said.first())
  }

  @Test
  fun `a slice asked for by name fails before any call when its key is missing or a placeholder`() {
    val absent = run(provider(careful), SliceRuns.SLICE to "test-host")
    keep("$key=changeme", "$secret=changeme")
    val placeholder = run(provider(careful), SliceRuns.SLICE to "test-host")

    assertThat(absent?.message)
        .isEqualTo(
            "No key for $id on test: set $key and $secret in conformance.test.env, which does " +
                "not exist: run ./gradlew :provider-imp-$id:bootstrapConformance to create it")
    assertThat(placeholder?.message)
        .isEqualTo("No key for $id on test: set $key and $secret in conformance.test.env")
    assertThat(setUps).isEmpty()
  }

  @Test
  fun `an environment's run leaves out the slice whose key is missing, says why, and runs the rest`() {
    keep("$key=changeme", "$secret=changeme")

    val failed = run(provider(careful, venue), SliceRuns.ENV to "test")

    assertThat(failed).isEqualTo(null)
    assertThat(setUps.map { it.slice.name }).isEqualTo(listOf("test-venue"))
    assertThat(said)
        .contains(
            "Left out  test-host: No key for $id on test: set $key and $secret in " +
                "conformance.test.env")
    assertThat(Files.exists(reports.resolve("test-venue.txt"))).isTrue()
    assertThat(Files.exists(reports.resolve("test-host.tsv"))).isFalse()
  }

  @Test
  fun `the slice's own settings win, then the process's environment, then the file`() {
    keep("$key=from-the-file", "$secret=the-file's", "PLUREX_CONFORMANCE_PAUSE_MILLIS=7")
    val settings = "PLUREX_PROVIDER_${id.uppercase()}"

    val failed =
        run(
            provider(careful),
            SliceRuns.SLICE to "test-host",
            key to "from-the-process",
            "${settings}_ENV" to "prod",
            LiveRun.TRADE to "true")

    assertThat(failed).isEqualTo(null)
    val setUp = setUps.single()
    assertThat(setUp.credential?.key).isEqualTo("from-the-process")
    assertThat(setUp.credential?.secret).isEqualTo("the-file's")
    assertThat(setUp.settings["env"]).isEqualTo("test")
    assertThat(setUp.env(LiveRun.TRADE)).isEqualTo("false")
    assertThat(setUp.env(LiveRun.PAUSE_MILLIS)).isEqualTo("7")
  }

  @Test
  fun `a skip the slice does not accept fails the run, is told apart, and shows in the plan`() {
    keep("$key=a-key", "$secret=a-secret")
    val provider = provider(strict)

    val failed = run(provider, SliceRuns.SLICE to "test-host")

    assertThat(failed).isNotNull()
    assertThat(failed is AssertionError).isTrue()
    assertThat(failed?.message.orEmpty()).contains("UNEXPECTED SKIP  leverage-setting (SPOT)")
    assertThat(Files.readString(reports.resolve("test-host.txt"))).contains("UNEXPECTED SKIP")
    said.clear()
    run(provider)
    assertThat(said.first()).contains("**Gaps**")
    assertThat(said.first()).contains("\n- `test-host`: FAILED: ")
  }

  @Test
  fun `a slice that passes is kept as its last result, and a narrowed run is not`() {
    keep("$key=a-key", "$secret=a-secret")
    val provider = provider(careful)

    val narrowed = run(provider, SliceRuns.SLICE to "test-host", LiveRun.SCOPES to "DESCRIPTION")
    val kept = Files.exists(reports.resolve("test-host.tsv"))
    val whole = run(provider, SliceRuns.SLICE to "test-host")

    assertThat(narrowed).isEqualTo(null)
    assertThat(kept).isFalse()
    assertThat(Files.exists(reports.resolve("test-host-narrowed.txt"))).isTrue()
    assertThat(whole).isEqualTo(null)
    assertThat(SliceRuns.records(provider.plan, reports).getValue("test-host").passes).isTrue()
    assertThat(said.last()).contains("slice test-host: Passed: ")
  }

  @Test
  fun `a slice or an environment that is not the plan's is refused, saying what there is`() {
    val provider = provider(careful)

    assertThat(run(provider, SliceRuns.SLICE to "prod-host")?.message.orEmpty())
        .contains("test-host")
    assertThat(run(provider, SliceRuns.ENV to "live")?.message)
        .isEqualTo("PLUREX_CONFORMANCE_ENV is 'live': it must be one of prod, test, demo")
    assertThat(run(provider, SliceRuns.ENV to "demo")?.message)
        .isEqualTo("$id has no slice on demo. It has slices on test")
    assertThat(run(provider, SliceRuns.ENV to "test", SliceRuns.SLICE to "test-host")?.message)
        .isEqualTo("Run either one slice (-Pslice) or an environment's slices (-Penv), not both")
    assertThat(setUps).isEmpty()
  }

  @Test
  fun `the bootstrap makes the provider's files of keys and runs nothing`() {
    val failed = run(provider(careful), SliceRuns.RUN to SliceRuns.BOOTSTRAP)

    assertThat(failed).isEqualTo(null)
    assertThat(setUps).isEmpty()
    assertThat(Files.readString(root.resolve("conformance.test.env")))
        .contains("\n$key=$PLACEHOLDER\n$secret=$PLACEHOLDER\n")
    assertThat(Files.exists(root.resolve("conformance.prod.env"))).isFalse()
  }
}
