package io.plurex.sdk.provider.paper

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Server
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.FakePaperHost
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.MarketStatus
import io.plurex.sdk.execution.PaperAccountHost
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.contract.RemoteExecutionHost
import io.plurex.sdk.execution.contract.RemotePaperExecutionHost
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.contract.toStatusException
import io.plurex.sdk.execution.hosts.v1.Host as HostP
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.ListHostsRequest
import io.plurex.sdk.execution.hosts.v1.ListHostsResponse
import io.plurex.sdk.execution.hosts.v1.ListMarketsRequest
import io.plurex.sdk.execution.hosts.v1.ListMarketsResponse
import io.plurex.sdk.execution.hosts.v1.Market as MarketP
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * Tests the paper provider against a fake cloud. The provider offers the hosts that the cloud
 * lists, and reaches each one over the contract, with the venues and statuses that the cloud gives.
 * It reports an error if the cloud does not answer or leaves those out. It does not close a channel
 * that it was given.
 */
class PaperProviderTest {
  private var server: Server? = null
  private var channel: ManagedChannel? = null

  @AfterEach
  fun stop() {
    channel?.shutdownNow()
    server?.shutdownNow()
  }

  /** A fake cloud whose `ListHosts` returns [list]. */
  private fun cloud(list: suspend () -> List<Host>): ManagedChannel = cloudSending {
    list().map { it.toContract() }
  }

  /** A fake cloud that returns the hosts of [list] unchanged, and [markets] for any of them. */
  private fun cloudSending(
      markets: List<MarketP> = emptyList(),
      list: suspend () -> List<HostP>,
  ): ManagedChannel {
    val name = InProcessServerBuilder.generateName()
    server =
        InProcessServerBuilder.forName(name)
            .addService(
                object : HostServiceCoroutineImplBase() {
                  override suspend fun listHosts(request: ListHostsRequest): ListHostsResponse =
                      ListHostsResponse.newBuilder().addAllItems(list()).build()

                  override suspend fun listMarkets(
                      request: ListMarketsRequest
                  ): ListMarketsResponse =
                      ListMarketsResponse.newBuilder().addAllItems(markets).build()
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
  fun `a key that is not a paper account's is refused and never sent`() {
    runBlocking {
      val paper = FakePaperHost().host
      val offered = PaperProvider(cloud { listOf(paper) }).hosts().single()
      val exchangeKey = Credential.ApiKey(paper.providerId, "an-exchange-key", "a-secret")
      val paperKey = Credential.ApiKey(paper.providerId, "plxp_key", "a-secret")

      val calls =
          listOf<suspend (Credential) -> Any?>(
              { offered.listWallets(it) },
              { offered.subscribeToOrders(it).first() },
              { (offered as PaperAccountHost).getFeeSettings(it) },
          )
      for (call in calls) {
        val refused = runCatching { call(exchangeKey) }.exceptionOrNull() as ExecutionHostException
        assertThat(refused.error.code).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
        assertThat(refused.error.message)
            .isEqualTo(
                "The key for ${paper.providerId} is not a paper account's: " +
                    "a paper API key starts with plxp_")
        // The fake cloud serves no account, so a call that is sent fails in another way.
        val sent = runCatching { call(paperKey) }.exceptionOrNull() as ExecutionHostException
        assertThat(sent.error.code).isNotEqualTo(ErrorCodes.INVALID_CREDENTIAL)
      }
    }
  }

  @Test
  fun `a host's venues, and each market's venue and status, are the cloud's`() {
    runBlocking {
      val paper = FakePaperHost().host.copy(venueIds = listOf("bybit", "another-venue"))
      val markets =
          listOf(
              FakeExecutionHost.SPOT_MARKET.copy(venueId = "bybit"),
              FakeExecutionHost.PERP_MARKET.copy(
                  venueId = "another-venue", status = MarketStatus.Closed),
              FakeExecutionHost.INVERSE_MARKET.copy(
                  venueId = "bybit", status = MarketStatus.Other("PreLaunch")))
      val provider =
          PaperProvider(
              cloudSending(markets.map { it.toContract() }) { listOf(paper.toContract()) })

      val offered = provider.hosts().single()

      assertThat(offered.host.venueIds).containsExactly("bybit", "another-venue")
      assertThat(offered.listMarkets().items).isEqualTo(markets)
    }
  }

  @Test
  fun `a cloud that lists a host without its venues has no hosts to offer, and says what is missing`() {
    runBlocking {
      val without = FakePaperHost().host.toContract().toBuilder().clearVenueIds().build()
      val provider = PaperProvider(cloudSending { listOf(without) })

      val refused = runCatching { provider.hosts() }.exceptionOrNull() as ExecutionHostException

      assertThat(refused.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
      assertThat(refused.error.message)
          .isEqualTo(
              "The host fake-paper, as the server lists it, cannot be used: " +
                  "The host fake-paper names no venue its markets trade on")
    }
  }

  @Test
  fun `a market the cloud sends without its venue or its status fails the listing, and says which`() {
    runBlocking {
      val paper = FakePaperHost().host.toContract()
      val whole = FakeExecutionHost.SPOT_MARKET.toContract()
      suspend fun refusalOf(market: MarketP): ExecutionHostException {
        val host = PaperProvider(cloudSending(listOf(market)) { listOf(paper) }).hosts().single()
        return runCatching { host.listMarkets() }.exceptionOrNull() as ExecutionHostException
      }

      val noVenue = refusalOf(whole.toBuilder().clearVenueId().build())
      assertThat(noVenue.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
      assertThat(noVenue.error.message)
          .isEqualTo(
              "A market that the host fake-paper lists cannot be used: " +
                  "The market BTCUSDT names no venue it trades on")

      val noStatus = refusalOf(whole.toBuilder().clearStatus().build())
      assertThat(noStatus.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
      assertThat(noStatus.error.message)
          .isEqualTo(
              "A market that the host fake-paper lists cannot be used: " +
                  "MarketStatus.status is not set")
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
  fun `a cloud that cannot be reached has no hosts to offer, and says where it was called`() {
    runBlocking {
      // A port on this machine that nothing listens on.
      val port = ServerSocket(0).use { it.localPort }
      val nobody = ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build()
      channel = nobody

      val refused =
          runCatching { PaperProvider(nobody).hosts() }.exceptionOrNull() as ExecutionHostException

      assertThat(refused.error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(refused.error.message)
          .isEqualTo("Plurex Cloud cannot be reached at 127.0.0.1:$port")
    }
  }

  @Test
  fun `a cloud that answers that it is unavailable is passed on as it answered`() {
    runBlocking {
      val provider =
          PaperProvider(
              cloud {
                throw ExecutionError(ErrorCodes.UNAVAILABLE, "Back soon").toStatusException()
              })

      val refused = runCatching { provider.hosts() }.exceptionOrNull() as ExecutionHostException

      assertThat(refused.error).isEqualTo(ExecutionError(ErrorCodes.UNAVAILABLE, "Back soon"))
    }
  }

  @Test
  fun `closing it leaves a channel it was given open`() {
    val given = cloud { emptyList() }

    PaperProvider(given).close()

    assertThat(given.isShutdown).isFalse()
  }

  @Test
  fun `made as a gateway makes it, it calls nobody, and is closed`() {
    made(proxies = null).close()
  }

  @Test
  fun `it leaves by the proxies it is given, and by the next when the first is not reached`() {
    val closed = ServerSocket(0).use { it.localPort }
    ServerSocket(0).use { proxy ->
      val asked = CompletableDeferred<String>()
      thread(isDaemon = true) {
        runCatching {
          proxy.accept().use { asked.complete(it.getInputStream().bufferedReader().readLine()) }
        }
      }
      val unresolved =
          Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.invalid", 1))
      made(listing(unresolved, http(closed), http(proxy.localPort))).use { provider ->
        val refused = refusalOf(provider)

        assertThat(refused.error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
        assertThat(runBlocking { withTimeout(5.seconds) { asked.await() } })
            .isEqualTo("CONNECT app.plurex.io:443 HTTP/1.1")
      }
    }
  }

  @Test
  fun `given only a way gRPC cannot use, it leaves by no other`() {
    val socks = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 1))

    made(listing(socks)).use { provider ->
      val refused = refusalOf(provider)

      assertThat(refused.error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(generateSequence<Throwable>(refused) { it.cause }.joinToString { "${it.message}" })
          .contains("No HTTP proxy, and no direct way, is given to app.plurex.io")
    }
  }

  private fun made(proxies: ProxySelector?): Provider =
      PaperProviderFactory().create(ProviderSettings("paper") { null }, proxies)

  private fun refusalOf(provider: Provider) =
      runCatching { runBlocking { provider.hosts() } }.exceptionOrNull() as ExecutionHostException

  private fun http(port: Int) = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))

  private fun listing(vararg proxies: Proxy): ProxySelector =
      object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = proxies.toList()

        override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {}
      }
}
