package io.plurex.sdk.conformance

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.ProviderEnvironment
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/** Tests a slice's expectations and a plan's coverage, using the in-memory exchanges. */
class SliceTest {
  private val book = TopOfBookSource { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) }
  private val types = setOf(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)

  private fun config(trade: Boolean) =
      ConformanceConfig(
          allowOrdersToTrade = trade,
          badCredential = Credential.ApiKey(FakeExecutionHost.ID, "nobody", "nothing"),
          missingOrderId = "999",
          patience = 300.milliseconds,
          streamPatience = 300.milliseconds,
      )

  private fun hostRun(trade: Boolean, host: FakeExecutionHost = FakeExecutionHost()) = runBlocking {
    Conformance.assess(host, host.account, book, config(trade))
  }

  private val venueRun by lazy {
    runBlocking {
      VenueConformance.assess(
          FakeExecutionVenue(),
          null,
          VenueConformanceConfig(
              patience = 300.milliseconds,
              streamPatience = 2000.milliseconds,
              quietPatience = 100.milliseconds))
    }
  }

  private fun host(name: String, trade: Boolean) =
      Slice(
          name, SliceTarget.HOST, ProviderEnvironment.TEST, trade = trade, instrumentTypes = types)

  private val undeclared = "what the host, or a market, does not declare"
  private val nothing = "what a market declares leaves nothing to try"

  private fun Slice.acceptingWhatDoesNotApply() =
      accepting(SkipClass.NOT_DECLARED, undeclared).accepting(SkipClass.NOTHING_TO_CHECK, nothing)

  @Test
  fun `every check has an ID its catalogue lists, with its scope and whether it is of a market`() {
    val ran = hostRun(trade = true).records.map { it.check }
    val listed = HostChecks.KINDS.associateBy { it.id }

    assertThat(ran.map { it.id }.toSet()).isEqualTo(listed.keys)
    for (check in ran) {
      val kind = listed.getValue(check.id)
      assertThat(check.scope.name, name = check.id).isEqualTo(kind.scope)
      assertThat(check.instrument != null, name = check.id).isEqualTo(kind.perMarket)
    }
    assertThat(HostChecks.KINDS.map { it.id }.distinct().size).isEqualTo(HostChecks.KINDS.size)
  }

  @Test
  fun `every check of a venue has an ID its catalogue lists`() {
    val ran = venueRun.records.map { it.check }
    val listed = VenueChecks.KINDS.associateBy { it.id }

    assertThat((ran.map { it.id }.toSet() - listed.keys)).isEmpty()
    for (check in ran) {
      val kind = listed.getValue(check.id)
      assertThat(check.scope.name, name = check.id).isEqualTo(kind.scope)
      assertThat(check.instrument != null, name = check.id).isEqualTo(kind.perMarket)
    }
    assertThat(VenueChecks.KINDS.map { it.id }.distinct().size).isEqualTo(VenueChecks.KINDS.size)
  }

  @Test
  fun `the checks that trade are the ones a run with trading off skips for it`() {
    val skippedForIt =
        hostRun(trade = false)
            .records
            .filter { (it.result as? CheckResult.Skipped)?.why == SkipClass.TRADING_OFF }
            .map { it.check.id }
            .toSet()

    assertThat(skippedForIt).isEqualTo(HostChecks.KINDS.filter { it.trades }.map { it.id }.toSet())
  }

  @Test
  fun `a slice that accepts no skip does not pass a run that skipped, and says which were skipped`() {
    val verdict = host("strict", trade = true).judge(hostRun(trade = true))

    assertThat(verdict.failed).isEmpty()
    assertThat(verdict.passes).isFalse()
    assertThat(verdict.unexpectedSkips.map { it.id to it.instrumentType })
        .contains("leverage-setting" to InstrumentType.SPOT)
    assertThat(verdict.unexpectedSkips.map { it.why }.toSet()).isEqualTo(DOES_NOT_APPLY)
    assertThat(verdict.format())
        .contains("UNEXPECTED SKIP  leverage-setting (SPOT) [NOT_DECLARED]: Neither the host nor")
    assertThat(runCatching { verdict.requirePasses() }.exceptionOrNull() is AssertionError).isTrue()
  }

  @Test
  fun `a slice passes when every skip is one it accepts, by its class`() {
    val slice = host("declared", trade = true).acceptingWhatDoesNotApply()

    val verdict = slice.judge(hostRun(trade = true))

    assertThat(verdict.unexpectedSkips).isEmpty()
    assertThat(verdict.passes).isTrue()
    assertThat(
            verdict.outcomes.filter { it.outcome == Outcome.SKIPPED }.map { it.accepted }.toSet())
        .isEqualTo(setOf(undeclared, nothing))
    verdict.requirePasses()
  }

  @Test
  fun `a run with trading off is not passed by a slice that does not accept that`() {
    val run = hostRun(trade = false)
    val forgot = host("forgot", trade = false).acceptingWhatDoesNotApply()
    val said = forgot.accepting(SkipClass.TRADING_OFF, "another slice trades")

    assertThat(forgot.judge(run).unexpectedSkips.map { it.why }.toSet())
        .isEqualTo(setOf(SkipClass.TRADING_OFF))
    assertThat(forgot.judge(run).passes).isFalse()
    assertThat(said.judge(run).passes).isTrue()
  }

  @Test
  fun `a skip is accepted by its check, of one kind of instrument, and no further`() {
    val run = hostRun(trade = true)
    val one =
        host("one", trade = true)
            .accepting("leverage-setting", "spot has no leverage", InstrumentType.SPOT)

    val verdict = one.judge(run)

    assertThat(verdict.outcomes.single { it.accepted != null }.id).isEqualTo("leverage-setting")
    assertThat(verdict.unexpectedSkips.map { it.id }).contains("leverage-out-of-range")
    assertThat(verdict.passes).isFalse()
  }

  @Test
  fun `a failed check fails its slice, apart from what was skipped`() {
    val slice = host("faulty", trade = true).acceptingWhatDoesNotApply()
    val run = hostRun(trade = true, FakeExecutionHost(setOf(Fault.OVERSTATES_A_MARKET_BALANCE)))

    val verdict = slice.judge(run)

    assertThat(verdict.failed.map { it.id }).containsExactly("balance-consistency")
    assertThat(verdict.unexpectedSkips).isEmpty()
    assertThat(verdict.passes).isFalse()
    assertThat(verdict.summary).contains("FAILED: ")
  }

  @Test
  fun `a kind of instrument the slice is of and no market was checked in is a fault of the run`() {
    val spotOnly = FakeExecutionHost(markets = listOf(FakeExecutionHost.SPOT_MARKET))
    val slice = host("wide", trade = true).acceptingWhatDoesNotApply()

    val verdict = slice.judge(hostRun(trade = true, spotOnly))

    assertThat(verdict.passes).isFalse()
    assertThat(verdict.faults).contains("No check ran in any PERP market")
  }

  @Test
  fun `a slice is held to names, scopes and skips that exist`() {
    fun messageOf(make: () -> Any?) = runCatching(make).exceptionOrNull()?.message

    assertThat(messageOf { host("Test Host", trade = false) }).isNotNull().contains("lower case")
    assertThat(
            messageOf {
              Slice(
                  "v",
                  SliceTarget.VENUE,
                  ProviderEnvironment.TEST,
                  trade = true,
                  instrumentTypes = types)
            })
        .isEqualTo("v is a venue slice: it cannot place orders, so trade must be false")
    assertThat(messageOf { host("h", trade = false).copy(scopes = setOf("CANDLES")) })
        .isNotNull()
        .contains("names the unknown scopes [CANDLES]")
    assertThat(messageOf { host("h", trade = false).accepting("no-such-check", "why") })
        .isEqualTo("h accepts a skip of 'no-such-check', which is not a check of its target")
    assertThat(messageOf { ConformancePlan("fake", listOf(host("h", false), host("h", true))) })
        .isEqualTo("Some slices of fake share a name: [h]")
  }

  private val careful =
      host("test-host", trade = false)
          .acceptingWhatDoesNotApply()
          .accepting(SkipClass.TRADING_OFF, "test-host-trade trades")
  private val trading = host("test-host-trade", trade = true).acceptingWhatDoesNotApply()
  private val venue =
      Slice(
              "prod-venue",
              SliceTarget.VENUE,
              ProviderEnvironment.PROD,
              instrumentTypes = venueRun.markets.map { it.instrument.type }.toSet(),
              whyProduction = "public market data takes no key")
          .accepting(SkipClass.NOT_DECLARED, "the venue takes no credential")
          .accepting(SkipClass.NOTHING_TO_CHECK, "the venue in memory supports every read")

  private fun record(slice: Slice, verdict: SliceVerdict) =
      slice.name to SliceRecord.of(verdict, "2026-12-03")

  @Test
  fun `a slice's record is read back as it was written`() {
    val (_, written) = record(careful, careful.judge(hostRun(trade = false)))

    assertThat(SliceRecord.decode(written.encode())).isEqualTo(written)
    assertThat(SliceRecord.decode("not a record")).isNull()
  }

  @Test
  fun `before any slice is run, every check a slice expects is not run, and the rest not covered`() {
    val plan = ConformancePlan("fake", listOf(careful))

    val coverage = plan.coverage()

    assertThat(coverage.map { it.coverage }.toSet())
        .isEqualTo(setOf(Coverage.NOT_RUN, Coverage.NOT_COVERED))
    assertThat(coverage.filter { it.coverage == Coverage.NOT_COVERED }.map { it.kind.id }.toSet())
        .isEqualTo(HostChecks.KINDS.filter { it.trades }.map { it.id }.toSet())
    assertThat(plan.status()).isEqualTo(ConformancePlan.GAPS)
  }

  @Test
  fun `a plan whose slices passed everything that applies is fully covered`() {
    val plan = ConformancePlan("fake", listOf(careful, trading, venue))
    val results =
        mapOf(
            record(careful, careful.judge(hostRun(trade = false))),
            record(trading, trading.judge(hostRun(trade = true))),
            record(venue, venue.judge(venueRun)))

    assertThat(results.values.map { it.passes }.toSet()).isEqualTo(setOf(true))
    assertThat(plan.gaps(results)).isEmpty()
    assertThat(plan.status(results)).isEqualTo(ConformancePlan.FULLY_COVERED)
    val coverage = plan.coverage(results)
    // A check of something the market does not declare does not apply, and is not a gap.
    assertThat(
            coverage
                .single {
                  it.kind.id == "leverage-setting" && it.instrumentType == InstrumentType.SPOT
                }
                .coverage)
        .isEqualTo(Coverage.DOES_NOT_APPLY)
    // Only the slice that trades covers the checks that need a trade.
    assertThat(
            coverage
                .single { it.kind.id == "fills" && it.instrumentType == InstrumentType.PERP }
                .slices)
        .containsExactly("test-host-trade")
    assertThat(plan.markdown(results)).contains("**Fully covered**")
    assertThat(plan.markdown(results)).contains("\n- `test-host`: Passed: ")
  }

  @Test
  fun `a slice not run, a slice that failed and a part not built are each a gap, with why`() {
    val plan =
        ConformancePlan(
            "fake",
            listOf(careful, trading.copy(needs = "a key"), venue),
            notBuilt = listOf(NotBuilt("host, algo", "the service is not spoken")))
    val faulty = hostRun(trade = false, FakeExecutionHost(setOf(Fault.OVERSTATES_A_MARKET_BALANCE)))
    val results =
        mapOf(record(careful, careful.judge(faulty)), record(venue, venue.judge(venueRun)))

    val gaps = plan.gaps(results)

    assertThat(plan.status(results)).isEqualTo(ConformancePlan.GAPS)
    assertThat(gaps.first()).isEqualTo(Gap("host, algo", "not built: the service is not spoken"))
    assertThat(gaps[1].where).isEqualTo("slice `test-host`")
    assertThat(gaps[1].why).contains("its last run did not pass (2026-12-03): FAILED: ")
    assertThat(gaps[1].checks).containsExactly("host: balance-consistency")
    // Checks that wait for a slice that has not run are one gap, which names the slice and what it
    // needs.
    val notRun = gaps.single { it.where.startsWith("not run") }
    assertThat(notRun.where).isEqualTo("not run: `test-host-trade`")
    assertThat(notRun.why.endsWith("wait on this slice. It needs a key")).isTrue()
    assertThat(notRun.checks.single().startsWith("host: ORDERS ")).isTrue()
    assertThat(gaps.size).isEqualTo(3)
    assertThat(plan.markdown(results)).contains("- **slice `test-host`:**")
    assertThat(plan.markdown(results)).contains("\n  - host: balance-consistency\n")
    assertThat(plan.markdown(results)).contains("**Gaps**\n\n- **host, algo:** not built")
  }

  @Test
  fun `a check passed in one environment is covered, whatever was not run in another`() {
    val elsewhere =
        careful.copy(
            name = "prod-host",
            environment = ProviderEnvironment.PROD,
            whyProduction = "it repeats the test host",
            confirmation = true)
    val plan = ConformancePlan("fake", listOf(careful, trading, elsewhere))
    val results =
        mapOf(
            record(careful, careful.judge(hostRun(trade = false))),
            record(trading, trading.judge(hostRun(trade = true))))

    assertThat(plan.gaps(results)).isEmpty()
    assertThat(plan.markdown(results))
        .contains(
            "| `prod-host` | host | PROD | - | off | optional confirmation: it repeats the " +
                "test host |\n")
    // The last results are listed separately, after the part that goes in the plugin's document.
    assertThat(plan.markdown(results)).contains("\n- `prod-host`: Not run\n")
  }

  @Test
  fun `a slice on production says why it is there, or is refused`() {
    val refused = runCatching {
      host("prod-host", trade = false).copy(environment = ProviderEnvironment.PROD)
    }

    assertThat(refused.exceptionOrNull()?.message)
        .isEqualTo(
            "prod-host runs on production but does not say why: run conformance off " +
                "production wherever you can")
  }

  @Test
  fun `a confirmation covers nothing, so what only it would cover is a gap`() {
    val confirming =
        careful.copy(
            name = "prod-host",
            environment = ProviderEnvironment.PROD,
            whyProduction = "it repeats the test host",
            confirmation = true)
    val plan = ConformancePlan("fake", listOf(confirming))
    val results = mapOf(record(confirming, confirming.judge(hostRun(trade = false))))

    assertThat(results.values.single().passes).isTrue()
    assertThat(plan.coverage(results).map { it.coverage }.toSet())
        .isEqualTo(setOf(Coverage.NOT_COVERED))
    assertThat(plan.status(results)).isEqualTo(ConformancePlan.GAPS)
  }

  @Test
  fun `a skip accepted because the check does not apply leaves the check to the run to find`() {
    val named =
        careful.accepting(
            "order-minimum-size",
            "the least size is the increment",
            skipClass = SkipClass.NOTHING_TO_CHECK)
    val refusedByName = careful.accepting("order-minimum-size", "not looked at here")
    val kind = HostChecks.KINDS.single { it.id == "order-minimum-size" }

    assertThat(named.expects(kind, InstrumentType.SPOT)).isTrue()
    assertThat(refusedByName.expects(kind, InstrumentType.SPOT)).isFalse()
  }

  @Test
  fun `what a run found does not apply is settled, unless a slice of other kinds is still to run`() {
    val spot = careful.copy(name = "spot-host", instrumentTypes = setOf(InstrumentType.SPOT))
    val again = spot.copy(name = "spot-again", environment = ProviderEnvironment.DEMO)
    val futures = careful.copy(name = "futures-host", instrumentTypes = setOf(InstrumentType.PERP))
    val spotOnly = FakeExecutionHost(markets = listOf(FakeExecutionHost.SPOT_MARKET))
    val results = mapOf(record(spot, spot.judge(hostRun(trade = false, spotOnly))))
    fun standing(plan: ConformancePlan, id: String, type: InstrumentType?) =
        plan.coverage(results).single { it.kind.id == id && it.instrumentType == type }.coverage

    val same = ConformancePlan("fake", listOf(spot, again))
    val other = ConformancePlan("fake", listOf(spot, futures))

    assertThat(standing(same, "leverage-setting", InstrumentType.SPOT))
        .isEqualTo(Coverage.DOES_NOT_APPLY)
    assertThat(standing(other, "leverage-setting", InstrumentType.SPOT))
        .isEqualTo(Coverage.DOES_NOT_APPLY)
    assertThat(standing(other, "leverage-setting", InstrumentType.PERP)).isEqualTo(Coverage.NOT_RUN)
  }

  @Test
  fun `a plan counts a split provider's coverage by component`() {
    val plan =
        ConformancePlan(
            "fake",
            listOf(careful, trading),
            component = { if (it == InstrumentType.SPOT) "spot" else "futures" })

    val table = plan.markdown()

    assertThat(table).contains("| host, not tied to one market | `test-host`, `test-host-trade` | ")
    assertThat(table).contains("| host, spot | `test-host`, `test-host-trade` | ")
    assertThat(table).contains("| host, futures | `test-host`, `test-host-trade` | ")
    assertThat(
            plan.coverage().filter { it.component == "futures" }.map { it.instrumentType }.toSet())
        .isEqualTo(setOf(InstrumentType.PERP, InstrumentType.PERP_INV))
  }
}
