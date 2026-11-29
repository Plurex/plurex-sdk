package io.plurex.sdk.conformance

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import io.plurex.sdk.execution.Credential
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ConformanceTest {
  private val book = TopOfBookSource { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) }

  private fun assess(
      host: FakeExecutionHost,
      topOfBook: TopOfBookSource = book,
      config: ConformanceConfig =
          ConformanceConfig(
              badCredential = Credential.ApiKey(FakeExecutionHost.ID, "nobody", "nothing"),
              missingOrderId = "999",
              patience = 300.milliseconds,
          ),
  ): ConformanceReport = runBlocking { Conformance.assess(host, host.account, topOfBook, config) }

  private fun ConformanceReport.namesOf(records: List<CheckRecord>) = records.map { it.check.name }

  @Test
  fun `a host that does what it declares conforms, with nothing skipped and no order left`() {
    val host = FakeExecutionHost()

    val report = assess(host)

    assertThat(report.namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.conforms).isTrue()
    assertThat(report.records.filter { it.result is CheckResult.Skipped }).isEmpty()
    assertThat(host.working()).isEmpty()
  }

  @Test
  fun `each thing a host gets wrong fails the check that is there for it, and no other`() {
    val caught =
        mapOf(
            Fault.KEEPS_A_CANCELLED_ORDER_OPEN to
                "A limit order rests and is cancelled in Spot(base=BTC, quote=USDT)",
            Fault.CANCELS_A_CLOSED_ORDER_AGAIN to
                "A limit order rests and is cancelled in Spot(base=BTC, quote=USDT)",
            Fault.REJECTS_A_MISSING_ORDER to "An order that does not exist is not found",
            Fault.TAKES_ANY_SIZE to
                "A size off the increment is refused in Spot(base=BTC, quote=USDT)",
            Fault.TAKES_ANY_CREDENTIAL to "A credential no account holds is rejected",
            Fault.ANSWERS_AN_UNSUPPORTED_READ to "A read that is not supported is refused as such",
            Fault.LISTS_AN_UNDECLARED_INSTRUMENT_TYPE to "The markets are listed and read back",
        )
    assertThat(caught.keys).isEqualTo(Fault.entries.toSet())

    for ((fault, check) in caught) {
      val host = FakeExecutionHost(setOf(fault))

      val report = assess(host)

      assertThat(report.namesOf(report.failed), name = "$fault\n${report.format()}")
          .containsExactly(check)
      assertThat(host.working(), name = "$fault leaves no order working").isEmpty()
    }
  }

  @Test
  fun `with no price to go by, the checks that place an order are skipped and nothing fails`() {
    val host = FakeExecutionHost()

    val report = assess(host, topOfBook = { TopOfBook(bid = null, ask = null) })

    assertThat(report.conforms).isTrue()
    assertThat(report.namesOf(report.records.filter { it.result is CheckResult.Skipped }))
        .containsExactly(
            "A limit order rests and is cancelled in Spot(base=BTC, quote=USDT)",
            "A size off the increment is refused in Spot(base=BTC, quote=USDT)",
        )
  }

  @Test
  fun `what was given no fixture is skipped, and the report says each outcome`() {
    val report = assess(FakeExecutionHost(), config = ConformanceConfig())

    assertThat(report.conforms).isTrue()
    assertThat(report.format()).contains("fake: 9 passed, 0 failed, 2 skipped")
    assertThat(report.format())
        .contains("[ORDERS] skipped  An order that does not exist is not found: No missing order")
  }
}
