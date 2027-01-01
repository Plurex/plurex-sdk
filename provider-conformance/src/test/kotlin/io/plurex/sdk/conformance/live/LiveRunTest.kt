package io.plurex.sdk.conformance.live

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.CheckRecord
import io.plurex.sdk.conformance.CheckResult
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.ConformanceReport
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.FixtureRecord
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.checks.MissingOrderCheck
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LiveRunTest {
  private fun env(vararg set: Pair<String, String>): Environment = { name -> set.toMap()[name] }

  private fun messageOf(call: () -> Any?): String? = runCatching(call).exceptionOrNull()?.message

  private val account = Credential.ApiKey("fake", "the-account", "its-secret")

  @Test
  fun `nothing set is the careful run, with the suite's own waits`() {
    val suite = ConformanceConfig()

    val run = LiveRun.from(env())

    assertThat(run)
        .isEqualTo(
            LiveRun(
                allowOrdersToTrade = false,
                markets = emptyList(),
                scopes = CheckScope.entries.toSet(),
                exclusiveAccount = true,
                allowOpenPositions = false,
                patience = suite.patience,
                pause = suite.pause))
  }

  @Test
  fun `a variable that is set and blank is one that is not set`() {
    val blank =
        env(
            LiveRun.TRADE to "",
            LiveRun.MARKETS to " ",
            LiveRun.SCOPES to "",
            LiveRun.EXCLUSIVE to "  ",
            LiveRun.PATIENCE_SECONDS to "")

    assertThat(LiveRun.from(blank)).isEqualTo(LiveRun.from(env()))
  }

  @Test
  fun `each variable changes its own setting and no other`() {
    val careful = LiveRun.from(env())

    assertThat(LiveRun.from(env(LiveRun.TRADE to "true")))
        .isEqualTo(careful.copy(allowOrdersToTrade = true))
    assertThat(LiveRun.from(env(LiveRun.TRADE to "TRUE")))
        .isEqualTo(careful.copy(allowOrdersToTrade = true))
    assertThat(LiveRun.from(env(LiveRun.EXCLUSIVE to "false")))
        .isEqualTo(careful.copy(exclusiveAccount = false))
    assertThat(LiveRun.from(env(LiveRun.ALLOW_POSITIONS to "true")))
        .isEqualTo(careful.copy(allowOpenPositions = true))
    assertThat(LiveRun.from(env(LiveRun.PATIENCE_SECONDS to "20")))
        .isEqualTo(careful.copy(patience = 20.seconds))
    assertThat(LiveRun.from(env(LiveRun.PAUSE_MILLIS to "250")))
        .isEqualTo(careful.copy(pause = 250.milliseconds))
    assertThat(LiveRun.from(env(LiveRun.PAUSE_MILLIS to "0")))
        .isEqualTo(careful.copy(pause = 0.milliseconds))
    assertThat(LiveRun.from(env(LiveRun.MARKETS to "BTC-USDT-SPOT, BTC-USDT-PERP,BTC-USD-PERPINV")))
        .isEqualTo(
            careful.copy(
                markets =
                    listOf(
                        Instrument.Spot("BTC", "USDT"),
                        Instrument.Perp("BTC", "USDT"),
                        Instrument.PerpInv("BTC", "USD"))))
    assertThat(LiveRun.from(env(LiveRun.SCOPES to "DESCRIPTION, portfolio")))
        .isEqualTo(careful.copy(scopes = setOf(CheckScope.DESCRIPTION, CheckScope.PORTFOLIO)))
  }

  @Test
  fun `a value that cannot be read fails, naming its variable and what it takes`() {
    assertThat(messageOf { LiveRun.from(env(LiveRun.TRADE to "yes")) })
        .isEqualTo("PLUREX_CONFORMANCE_TRADE is 'yes': it must be true or false")
    assertThat(messageOf { LiveRun.from(env(LiveRun.EXCLUSIVE to "0")) })
        .isEqualTo("PLUREX_CONFORMANCE_EXCLUSIVE is '0': it must be true or false")
    assertThat(messageOf { LiveRun.from(env(LiveRun.ALLOW_POSITIONS to "on")) })
        .isEqualTo("PLUREX_CONFORMANCE_ALLOW_POSITIONS is 'on': it must be true or false")
    assertThat(messageOf { LiveRun.from(env(LiveRun.PATIENCE_SECONDS to "0")) })
        .isEqualTo(
            "PLUREX_CONFORMANCE_PATIENCE_SECONDS is '0': it must be a whole number of at least 1")
    assertThat(messageOf { LiveRun.from(env(LiveRun.PATIENCE_SECONDS to "5s")) })
        .isEqualTo(
            "PLUREX_CONFORMANCE_PATIENCE_SECONDS is '5s': it must be a whole number of at least 1")
    assertThat(messageOf { LiveRun.from(env(LiveRun.PAUSE_MILLIS to "-1")) })
        .isEqualTo(
            "PLUREX_CONFORMANCE_PAUSE_MILLIS is '-1': it must be a whole number of at least 0")
    assertThat(messageOf { LiveRun.from(env(LiveRun.MARKETS to "BTC-USDT-SPOT,BTCUSDT")) })
        .isNotNull()
        .contains("PLUREX_CONFORMANCE_MARKETS names 'BTCUSDT', which is not an instrument name")
    assertThat(messageOf { LiveRun.from(env(LiveRun.SCOPES to "ORDERS,TRADES")) })
        .isNotNull()
        .contains("PLUREX_CONFORMANCE_SCOPES names 'TRADES', which is not one of DESCRIPTION")
  }

  @Test
  fun `the run selects the checks of the scopes it was given`() {
    val run = LiveRun(scopes = setOf(CheckScope.ORDERS))
    val checks = Conformance.checks(FakeExecutionHost.MARKETS)

    assertThat(checks.filter(run::select).map { it.scope }.toSet())
        .isEqualTo(setOf(CheckScope.ORDERS))
    assertThat(checks.filter(LiveRun()::select)).isEqualTo(checks)
  }

  @Test
  fun `the suite's configuration is the run's, with the markets it named read from the host`() {
    val host = FakeExecutionHost()
    val bad = Credential.ApiKey("fake", "nobody", "nothing")
    val run =
        LiveRun(
            allowOrdersToTrade = true,
            markets = listOf(FakeExecutionHost.PERP_MARKET.instrument),
            exclusiveAccount = false,
            allowOpenPositions = true,
            patience = 40.seconds,
            pause = 100.milliseconds)

    val config = runBlocking { run.config(host, bad, "BTC-USDT-SPOT::1") }

    assertThat(config)
        .isEqualTo(
            ConformanceConfig(
                markets = listOf(FakeExecutionHost.PERP_MARKET),
                allowOrdersToTrade = true,
                exclusiveAccount = false,
                allowOpenPositions = true,
                badCredential = bad,
                missingOrderId = "BTC-USDT-SPOT::1",
                patience = 40.seconds,
                streamPatience = 40.seconds,
                pause = 100.milliseconds))
  }

  @Test
  fun `the careful run's configuration is the suite's own, bar what the run was handed`() {
    val config = runBlocking { LiveRun.from(env()).config(FakeExecutionHost(), null, null) }

    assertThat(config).isEqualTo(ConformanceConfig())
    assertThat(config.allowOrdersToTrade).isEqualTo(false)
    assertThat(config.exclusiveAccount).isEqualTo(true)
  }

  @Test
  fun `a market the host does not list fails before anything is done`() {
    val run = LiveRun(markets = listOf(Instrument.Spot("DOGE", "ZAR")))

    val message = messageOf { runBlocking { run.config(FakeExecutionHost(), null, null) } }

    assertThat(message)
        .isEqualTo(
            "PLUREX_CONFORMANCE_MARKETS names DOGE-ZAR-SPOT, but fake lists no market for it: " +
                "NOT_FOUND")
  }

  @Test
  fun `the markets are loaded before one that is named is read`() {
    val fake = FakeExecutionHost()
    val named = FakeExecutionHost.MARKETS.first()
    var loaded = false
    val host =
        object : ExecutionHost by fake {
          override suspend fun refreshMarkets(maxAge: Duration) {
            loaded = true
          }

          override suspend fun getMarket(instrument: Instrument): Market {
            check(loaded) { "The markets are not loaded" }
            return fake.getMarket(instrument)
          }
        }

    val config = runBlocking {
      LiveRun(markets = listOf(named.instrument)).config(host, null, null)
    }

    assertThat(config.markets).containsExactly(named)
  }

  /**
   * The careful run, on a host that does everything it declares. Every order it places is a limit
   * order priced where nobody trades, or a trigger limit order. None of them trades, and nothing is
   * left.
   */
  @Test
  fun `the careful run places only orders that rest, and none of them trades`() {
    val host = FakeExecutionHost()
    val run = LiveRun.from(env())

    val report = runBlocking {
      Conformance.assess(
          host,
          host.account,
          { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) },
          run.config(host, null, null)
              .copy(patience = 300.milliseconds, streamPatience = 300.milliseconds),
          run::select)
    }

    assertThat(report.nothingFailed, name = report.format()).isTrue()
    assertThat(host.submitted.isNotEmpty()).isTrue()
    val others =
        host.submitted.filterNot { order ->
          when (val type = order.type) {
            is NewOrder.Limit ->
                if (order.side == OrderSide.BUY) type.price < BigDecimal("60000")
                else type.price > BigDecimal("60001")
            is NewOrder.TriggerLimit -> type.timeInForce == LimitOrderTif.GTC
            else -> false
          }
        }
    assertThat(others).isEmpty()
    assertThat(host.accepted().filter { it.sizeTraded.signum() != 0 }).isEmpty()
    assertThat(host.accepted().filter { it.state == OrderState.FILLED }).isEmpty()
    assertThat(host.working()).isEmpty()
    assertThat(host.positions()).isEmpty()
  }

  @Test
  fun `the bad credential is the one given, unless the environment gives another`() {
    val made = env().badCredential("fake", "BAD_KEY", "BAD_SECRET", "kkk", "sss", account)
    val overridden =
        env("BAD_KEY" to "other", "BAD_SECRET" to "hidden")
            .badCredential("fake", "BAD_KEY", "BAD_SECRET", "kkk", "sss", account)

    assertThat(listOf(made.providerId, made.key, made.secret)).containsExactly("fake", "kkk", "sss")
    assertThat(made.passphrase).isNull()
    assertThat(listOf(overridden.key, overridden.secret)).containsExactly("other", "hidden")
  }

  @Test
  fun `the bad credential may not be the account's own`() {
    val message = messageOf {
      env("BAD_KEY" to "the-account")
          .badCredential("fake", "BAD_KEY", "BAD_SECRET", "kkk", "sss", account)
    }

    assertThat(message)
        .isEqualTo(
            "BAD_KEY is the key of the account under test: it must be a key that no account has")
  }

  @Test
  fun `the missing order ID is the one given, unless the environment gives another that reads as one`() {
    assertThat(env().missingOrderId("MISSING", "BTC-USDT-SPOT::1")).isEqualTo("BTC-USDT-SPOT::1")
    assertThat(env("MISSING" to "ETH-USDT-PERP::abc").missingOrderId("MISSING", "BTC-USDT-SPOT::1"))
        .isEqualTo("ETH-USDT-PERP::abc")
    assertThat(
            messageOf { env("MISSING" to "12345").missingOrderId("MISSING", "BTC-USDT-SPOT::1") })
        .isEqualTo(
            "MISSING is '12345': it must be a market name, then the exchange's own order ID, as in " +
                "BTC-USDT-SPOT::1")
  }

  private val failing =
      ConformanceReport(
          hostId = "fake",
          records =
              listOf(
                  CheckRecord(MissingOrderCheck(), CheckResult.Failed("it was found"), null),
                  CheckRecord(MissingOrderCheck(), CheckResult.Passed("not found"), null)),
          fixtures =
              listOf(FixtureRecord("A clean account", "orders are left", IllegalStateException())))

  @Test
  fun `a report is written to a file named for its host`(@TempDir directory: Path) {
    val file = failing.publish(directory.resolve("reports").resolve("conformance"))

    assertThat(file.fileName.toString()).isEqualTo("fake.txt")
    assertThat(Files.readString(file)).isEqualTo(failing.format())
  }

  @Test
  fun `a report that does not conform fails, naming what failed`() {
    val message = messageOf { failing.requireConforms(Path.of("fake.txt")) }

    assertThat(message)
        .isNotNull()
        .contains(
            "fake does not conform. " +
                "Failed checks (1): An order that does not exist is not found. " +
                "Failed fixtures (1): A clean account (orders are left). " +
                "The report is at ")
    assertThat(runCatching { failing.requireConforms() }.exceptionOrNull() is AssertionError)
        .isTrue()
  }

  @Test
  fun `a report that conforms does not fail`() {
    val conforming =
        failing.copy(
            records = failing.records.drop(1),
            fixtures = emptyList(),
            markets = listOf(FakeExecutionHost.SPOT_MARKET))

    conforming.requireConforms()
    val message = messageOf { conforming.copy(leftOut = listOf("a check")).requireConforms() }
    assertThat(message)
        .isEqualTo(
            "fake does not conform. It was not a full run: 1 markets checked, 0 checks skipped " +
                "that may apply, 1 left out.")
  }
}
