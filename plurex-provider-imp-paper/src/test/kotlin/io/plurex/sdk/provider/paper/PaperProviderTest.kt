package io.plurex.sdk.provider.paper

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.FakePaperHost
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.PaperAccountHost
import io.plurex.sdk.execution.contract.RemoteExecutionHost
import io.plurex.sdk.execution.contract.RemotePaperExecutionHost
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.ListHostsRequest
import io.plurex.sdk.execution.hosts.v1.ListHostsResponse
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * The paper provider over a cloud that stands in: it offers what the cloud lists, each host reached
 * over the contract, says so when the cloud does not answer, and leaves a channel it was given to
 * whoever gave it.
 */
class PaperProviderTest {
  private var server: Server? = null
  private var channel: ManagedChannel? = null

  @AfterEach
  fun stop() {
    channel?.shutdownNow()
    server?.shutdownNow()
  }

  /** A cloud whose `ListHosts` is [list]. */
  private fun cloud(list: suspend () -> List<Host>): ManagedChannel {
    val name = InProcessServerBuilder.generateName()
    server =
        InProcessServerBuilder.forName(name)
            .addService(
                object : HostServiceCoroutineImplBase() {
                  override suspend fun listHosts(request: ListHostsRequest): ListHostsResponse =
                      ListHostsResponse.newBuilder()
                          .addAllItems(list().map { it.toContract() })
                          .build()
                })
            .build()
            .start()
    return InProcessChannelBuilder.forName(name).build().also { channel = it }
  }

  @Test
  fun `it offers the hosts the cloud lists, a paper host with what a paper account has of its own`() {
    runBlocking {
      val paper = FakePaperHost().host
      val exchange = FakeExecutionHost().host
      val provider = PaperProvider(cloud { listOf(paper, exchange) })

      val offered = provider.hosts()

      assertThat(offered.map { it.host }).containsExactly(paper, exchange)
      assertThat(offered[0]).isInstanceOf(RemotePaperExecutionHost::class)
      assertThat(offered[0]).isInstanceOf(PaperAccountHost::class)
      assertThat(offered[1]).isInstanceOf(RemoteExecutionHost::class)
    }
  }

  @Test
  fun `a cloud that does not answer has no hosts to offer, and says so`() {
    runBlocking {
      val provider = PaperProvider(cloud { awaitCancellation() }, patience = 100.milliseconds)

      val refused = runCatching { provider.hosts() }.exceptionOrNull() as ExecutionHostException

      assertThat(refused.error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `closing it leaves a channel it was given open`() {
    val given = cloud { emptyList() }

    PaperProvider(given).close()

    assertThat(given.isShutdown).isFalse()
  }

  @Test
  fun `made with no argument it calls nobody, and is closed`() {
    PaperProvider().close()
  }
}
