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
import io.plurex.sdk.execution.contract.RemoteProvider
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Runs the whole conformance suite against a host that is reached through a gateway. The suite
 * calls a [RemoteExecutionHost], which calls a gateway over gRPC, which calls the fake host. The
 * results must be the same as when the suite runs against the fake directly. This checks the
 * conversion in both directions, both streams, and how the credential and the errors are passed on.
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

  /** What is left on the fake's account. It is empty when a run has cleaned up. */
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
    // The gateway does not check a host's answers. So the direct run checks every answer and stream
    // message of the fake against the contract's rules.
    val expected = assess(ContractCheckingExecutionHost(direct), direct.account)
    assertThat(expected.conforms, name = expected.format()).isTrue()

    val fake = FakeExecutionHost(slow = slow)
    InProcessGateway(fake).use { gateway ->
      val remote = runBlocking { RemoteProvider(gateway.channel).hosts() }.single()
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

      // Nothing is left on the account or in the gateway. When the suite stops following a stream,
      // the gateway stops following the host's stream too.
      eventually { assertThat(gateway.onHostThread { fake.streams() }).isEqualTo(0) }
      assertThat(gateway.onHostThread { leftOn(fake) }).isEmpty()
      assertThat(leftOn(direct)).isEmpty()
      // The same orders were placed, and the same number of them traded.
      val traded = { host: FakeExecutionHost ->
        host.accepted().count { it.sizeTraded.signum() > 0 }
      }
      assertThat(gateway.onHostThread { fake.accepted().size }).isEqualTo(direct.accepted().size)
      assertThat(gateway.onHostThread { traded(fake) }).isEqualTo(traded(direct))
      // Each order reached the host as the suite wrote it. Only the client order ID differs,
      // because the suite makes a new one for each run.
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

/**
 * Repeats [check] until it passes, for up to two seconds, because a cancelled call is cleaned up a
 * short time later.
 */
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
