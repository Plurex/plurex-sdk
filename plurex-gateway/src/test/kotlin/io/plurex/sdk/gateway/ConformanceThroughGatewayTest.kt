package io.plurex.sdk.gateway

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.CheckRecord
import io.plurex.sdk.conformance.CheckResult
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.ConformanceReport
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.TopOfBookSource
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.execution.contract.RemoteExecutionHost
import io.plurex.sdk.execution.contract.RemoteExecutionHostSource
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The whole conformance suite, run against a host that is reached through a gateway: the suite
 * calls a [RemoteExecutionHost], which calls a gateway over gRPC, which calls the fake. What the
 * suite finds is held to what it finds of the fake itself. So the conversion both ways, the
 * credential's path, the errors' and both streams are held to everything the suite checks.
 */
class ConformanceThroughGatewayTest {
  private val book = TopOfBookSource { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) }
  private val config =
      ConformanceConfig(
          allowOrdersToTrade = true,
          badCredential = Credential.ApiKey(FakeExecutionHost.ID, "nobody", "nothing"),
          missingOrderId = "999",
          patience = 300.milliseconds,
          streamPatience = 300.milliseconds,
      )

  private fun assess(host: ExecutionHost, account: Credential): ConformanceReport = runBlocking {
    Conformance.assess(host, account, book, config)
  }

  private fun namesOf(records: List<CheckRecord>) = records.map { it.check.name }

  /** What is left on the fake's account, which is nothing when a run has cleaned up. */
  private fun leftOn(fake: FakeExecutionHost): List<Any> =
      fake.working() +
          fake.positions().entries +
          listOf(FakeExecutionHost.PERP_MARKET, FakeExecutionHost.INVERSE_MARKET).flatMap {
            listOfNotNull(
                fake.leverageOf(it).takeIf { leverage -> leverage.compareTo(BigDecimal.TEN) != 0 },
                fake.positionModeOf(it).takeIf { mode -> mode != PositionMode.NETTING })
          }

  private fun run(slow: Boolean) {
    val direct = FakeExecutionHost(slow = slow)
    // The gateway passes a host's answers on unchecked, so the host itself is where they are held
    // to the contract's rules: every answer and stream message of the fake, as the suite runs.
    val expected = assess(ContractCheckingExecutionHost(direct), direct.account)
    assertThat(expected.conforms, name = expected.format()).isTrue()

    val fake = FakeExecutionHost(slow = slow)
    InProcessGateway(fake).use { gateway ->
      val remote = runBlocking { RemoteExecutionHostSource(gateway.channel).hosts() }.single()
      assertThat(remote).isInstanceOf(RemoteExecutionHost::class)
      assertThat(remote.host).isEqualTo(fake.host)

      val report = assess(remote, fake.account)

      assertThat(namesOf(report.failed), name = report.format()).isEmpty()
      assertThat(report.fixtures.filter { it.failed }, name = report.format()).isEmpty()
      assertThat(report.conforms).isTrue()
      assertThat(namesOf(report.records)).isEqualTo(namesOf(expected.records))
      assertThat(namesOf(report.records.filter { it.passed }))
          .isEqualTo(namesOf(expected.records.filter { it.passed }))
      assertThat(report.skipped.map { it.check.name to (it.result as CheckResult.Skipped).reason })
          .isEqualTo(
              expected.skipped.map { it.check.name to (it.result as CheckResult.Skipped).reason })
      assertThat(namesOf(report.skipped)).isNotEmpty()
      assertThat(report.markets).isEqualTo(expected.markets)
      assertThat(report.notes).isEqualTo(expected.notes)
      assertThat(report.fixtures.map { it.name }).isEqualTo(expected.fixtures.map { it.name })

      // Nothing is left behind, on the account or in the gateway: a stream the suite stopped
      // following is one the gateway has stopped following the host's for.
      eventually { assertThat(gateway.onHostThread { fake.streams() }).isEqualTo(0) }
      assertThat(gateway.onHostThread { leftOn(fake) }).isEmpty()
      assertThat(leftOn(direct)).isEmpty()
      // The same orders were placed, and the same of them traded.
      val traded = { host: FakeExecutionHost ->
        host.accepted().count { it.sizeTraded.signum() > 0 }
      }
      assertThat(gateway.onHostThread { fake.accepted().size }).isEqualTo(direct.accepted().size)
      assertThat(gateway.onHostThread { traded(fake) }).isEqualTo(traded(direct))
      // Each order reached the host as the suite wrote it, bar the client order ID, which the
      // suite makes anew for each run.
      val orders = { host: FakeExecutionHost ->
        host.submitted.map { it.copy(clientOrderId = it.clientOrderId?.let { "one" }) }
      }
      assertThat(gateway.onHostThread { orders(fake) }).isEqualTo(orders(direct))
      assertThat(gateway.onHostThread { fake.balanceOf("BTC") }.stripTrailingZeros())
          .isEqualTo(direct.balanceOf("BTC").stripTrailingZeros())
      assertThat(gateway.logged).isEmpty()
    }
  }

  @Test
  fun `the suite finds through a gateway what it finds of the host itself`() = run(slow = false)

  @Test fun `and of a host that accepts before its reads show it`() = run(slow = true)
}

/** Holds [check] to pass within two seconds: what a cancelled call leaves is cleared soon after. */
fun eventually(check: () -> Unit) {
  val until = System.nanoTime() + 2_000_000_000L
  while (true) {
    try {
      return check()
    } catch (e: AssertionError) {
      if (System.nanoTime() > until) throw e
      Thread.sleep(20)
    }
  }
}
