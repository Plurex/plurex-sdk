package io.plurex.sdk.gateway

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualByComparingTo
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.grpc.Metadata
import io.grpc.StatusException
import io.grpc.stub.MetadataUtils
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.ConformanceReport
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.FakePaperHost
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.TopOfBookSource
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.contract.CREDENTIAL_METADATA
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.execution.contract.RemoteExecutionHostSource
import io.plurex.sdk.execution.contract.RemotePaperExecutionHost
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.contract.toExecutionHostException
import io.plurex.sdk.paper.v1.GetFeeSettingsRequest
import io.plurex.sdk.paper.v1.PaperAccountServiceGrpcKt.PaperAccountServiceCoroutineStub
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Paper through a gateway, as a program has it: the program calls a gateway, whose paper hosts are
 * the cloud's, each call passed on to it, as the paper provider has them. The cloud here is another
 * gateway, over a paper host in memory. So the contract is crossed twice each way, with the
 * credential the program sent.
 */
class PaperThroughGatewayTest {
  private val book = TopOfBookSource { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) }
  private val config =
      ConformanceConfig(
          allowOrdersToTrade = true,
          badCredential = Credential.PaperApiKey(FakePaperHost.ID, "plxp_nobody", "nothing"),
          missingOrderId = "999",
          patience = 300.milliseconds,
          streamPatience = 300.milliseconds,
      )

  private fun assess(host: ExecutionHost, account: Credential): ConformanceReport = runBlocking {
    Conformance.assess(host, account, book, config)
  }

  /**
   * A gateway with the paper provider, over a cloud that serves [paper], and what a program has.
   */
  private fun <T> throughGateway(
      paper: ExecutionHost,
      use: suspend (RemotePaperExecutionHost, InProcessGateway) -> T
  ): T =
      InProcessGateway(paper).use { cloud ->
        // What the paper provider offers a gateway: the cloud's hosts, each reached over the
        // contract.
        val offered = runBlocking { RemoteExecutionHostSource(cloud.channel).hosts() }
        InProcessGateway(*offered.toTypedArray()).use { gateway ->
          val remote = runBlocking { RemoteExecutionHostSource(gateway.channel).hosts() }.single()
          assertThat(remote).isInstanceOf(RemotePaperExecutionHost::class)
          assertThat(remote.host).isEqualTo(paper.host)
          runBlocking { use(remote as RemotePaperExecutionHost, gateway) }
              .also {
                assertThat(gateway.logged).isEmpty()
                assertThat(cloud.logged).isEmpty()
              }
        }
      }

  @Test
  fun `the suite finds of a paper host through a gateway what it finds of the host itself`() {
    val direct = FakePaperHost()
    val expected = assess(ContractCheckingExecutionHost(direct), direct.account)
    assertThat(expected.conforms, name = expected.format()).isTrue()

    val paper = FakePaperHost()
    val report = throughGateway(paper) { remote, _ -> assess(remote, paper.account) }

    assertThat(report.failed.map { it.check.name }, name = report.format()).isEmpty()
    assertThat(report.conforms, name = report.format()).isTrue()
    assertThat(report.records.map { it.check.name to it.passed })
        .isEqualTo(expected.records.map { it.check.name to it.passed })
  }

  @Test
  fun `a paper account's funds and fees are the cloud's, asked with the program's key`() {
    val paper = FakePaperHost()
    val key = paper.account
    throughGateway(paper) { remote, _ ->
      val settings = remote.getFeeSettings(key)
      assertThat(settings).isEqualTo(FakePaperHost.TIERS.let { paper.getFeeSettings(key) })
      assertThat(settings.selectedTier).isEqualTo(1)
      assertThat(settings.tiers.map { it.name }).containsExactly("Standard", "VIP")
      val perpetual = remote.getFeeRates(key, Instrument.Perp("BTC", "USDT"))
      assertThat(perpetual.takerPercent).isEqualByComparingTo(BigDecimal("0.055"))
      assertThat(perpetual.fractionDigits).isEqualTo(8)
      val spot = remote.getFeeRates(key, Instrument.Spot("BTC", "USDT"))
      assertThat(spot.fractionDigits).isNull()

      assertThat(remote.setFeeTier(key, 2).selectedTier).isEqualTo(2)
      assertThat(remote.getFeeRates(key, Instrument.Perp("BTC", "USDT")).makerPercent)
          .isEqualByComparingTo(BigDecimal("-0.005"))
      assertThat(refusalOf { remote.setFeeTier(key, 9) }).isEqualTo(ErrorCodes.REJECTED)

      val before = paper.fake.balanceOf("USDT")
      val deposited = remote.deposit(key, AssetValue("USDT", BigDecimal("250.5")))
      assertThat(deposited.total).isEqualByComparingTo(before + BigDecimal("250.5"))
      val withdrawn = remote.withdraw(key, AssetValue("USDT", BigDecimal("50.5")))
      assertThat(withdrawn.available).isEqualByComparingTo(before + BigDecimal("200"))
      assertThat(paper.fake.balanceOf("USDT")).isEqualByComparingTo(before + BigDecimal("200"))
      assertThat(refusalOf { remote.withdraw(key, AssetValue("USDT", BigDecimal("1000000"))) })
          .isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)

      val nobody = Credential.PaperApiKey(FakePaperHost.ID, "plxp_nobody", "nothing")
      assertThat(refusalOf { remote.deposit(nobody, AssetValue("USDT", BigDecimal.ONE)) })
          .isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    }
  }

  private suspend fun refusalOf(call: suspend () -> Any?): String? =
      try {
        call()
        null
      } catch (e: ExecutionHostException) {
        e.error.code
      } catch (e: StatusException) {
        e.toExecutionHostException().error.code
      }

  private fun InProcessGateway.paper(credential: Credential?): PaperAccountServiceCoroutineStub {
    val stub = PaperAccountServiceCoroutineStub(channel)
    if (credential == null) return stub
    val headers = Metadata()
    headers.put(CREDENTIAL_METADATA, credential.toContract().toByteArray())
    return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
  }

  @Test
  fun `the paper service is for a paper host and a paper account's key, and for nothing else`() {
    val feeSettings = GetFeeSettingsRequest.getDefaultInstance()
    val paper = FakePaperHost()
    throughGateway(paper) { _, gateway ->
      val exchangeKey = Credential.ApiKey(FakePaperHost.ID, "an-exchange-key", "a-secret")
      assertThat(refusalOf { gateway.paper(exchangeKey).getFeeSettings(feeSettings) })
          .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
      assertThat(refusalOf { gateway.paper(null).getFeeSettings(feeSettings) })
          .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
      val elsewhere = Credential.PaperApiKey("no-such-host", "plxp_key", "secret")
      assertThat(refusalOf { gateway.paper(elsewhere).getFeeSettings(feeSettings) })
          .isEqualTo(ErrorCodes.NOT_FOUND)
    }

    // An exchange's host has nothing of a paper account, whatever key is sent for it.
    val exchange = FakeExecutionHost()
    InProcessGateway(exchange).use { gateway ->
      runBlocking {
        assertThat(refusalOf { gateway.paper(exchange.account).getFeeSettings(feeSettings) })
            .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
        val paperKey = Credential.PaperApiKey(FakeExecutionHost.ID, "plxp_key", "secret")
        assertThat(refusalOf { gateway.paper(paperKey).getFeeSettings(feeSettings) })
            .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
      }
    }
    // And a host that takes a paper key, and is not a paper host as the kit has one, likewise.
    val bare = FakeExecutionHost(account = Credential.PaperApiKey("bare", "plxp_key", "secret"))
    InProcessGateway(bare).use { gateway ->
      runBlocking {
        assertThat(refusalOf { gateway.paper(bare.account).getFeeSettings(feeSettings) })
            .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
      }
    }
  }
}
