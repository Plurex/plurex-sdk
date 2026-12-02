package io.plurex.sdk.execution.contract

import assertk.assertThat
import assertk.assertions.isEqualTo
import io.grpc.ManagedChannel
import io.grpc.inprocess.InProcessChannelBuilder
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.hosts.v1.Host as HostP
import io.plurex.sdk.execution.hosts.v1.HostCapabilities
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * What a remote host does itself. Its calls are held to the whole conformance suite, through a
 * gateway, in `plurex-gateway`.
 */
class RemoteExecutionHostTest {
  /** A channel to nobody: a call that is sent fails with UNAVAILABLE. */
  private val nobody: ManagedChannel = InProcessChannelBuilder.forName("nobody-serves-this").build()

  private fun hostTaking(vararg types: CredentialType): Host =
      HostP.newBuilder()
          .setId("paper-bybit")
          .setProviderId("plurex-paper")
          .setPaper(HostP.Paper.newBuilder().setModelHostId("bybit"))
          .setCapabilities(HostCapabilities.getDefaultInstance())
          .addAllSupportedCredentialTypes(types.map { it.toContract() })
          .build()
          .toModel()

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @AfterEach
  fun stop() {
    nobody.shutdownNow()
  }

  @Test
  fun `a credential of a kind the host does not take is refused and sent nowhere`() {
    val paper = RemoteExecutionHost(nobody, hostTaking(CredentialType.PAPER_API_KEY))
    val live = Credential.ApiKey("plurex-paper", "key", "secret")

    assertThat(codeOf { paper.listWallets(live) }).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(codeOf { paper.subscribeToOrders(live).first() })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)

    val exchange = RemoteExecutionHost(nobody, hostTaking(CredentialType.API_KEY))
    val paperKey = Credential.PaperApiKey("plurex-paper", "plxp_key", "secret")
    assertThat(codeOf { exchange.cancelAllOrders(paperKey) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
  }

  @Test
  fun `a credential of another provider is refused and sent nowhere`() {
    val host = RemoteExecutionHost(nobody, hostTaking(CredentialType.PAPER_API_KEY))
    val elsewhere = Credential.PaperApiKey("paper-valr", "plxp_key", "secret")
    val namingTheHost = Credential.PaperApiKey("paper-bybit", "plxp_key", "secret")

    assertThat(host.host.providerId).isEqualTo("plurex-paper")
    assertThat(codeOf { host.listWallets(elsewhere) }).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(codeOf { host.listWallets(namingTheHost) }).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
  }

  @Test
  fun `a server that cannot be reached is unavailable`() {
    val host = RemoteExecutionHost(nobody, hostTaking(CredentialType.PAPER_API_KEY))
    val account = Credential.PaperApiKey("plurex-paper", "plxp_key", "secret")

    assertThat(codeOf { host.listWallets(account) }).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { host.getMarket(Instrument.Spot("BTC", "USDT")) })
        .isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { host.subscribeToTransactions(account).first() })
        .isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { RemoteExecutionHostSource(nobody).hosts() })
        .isEqualTo(ErrorCodes.UNAVAILABLE)
  }
}
