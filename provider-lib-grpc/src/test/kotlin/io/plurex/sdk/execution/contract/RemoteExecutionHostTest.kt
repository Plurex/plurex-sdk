package io.plurex.sdk.execution.contract

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Host
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketStatus
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import io.plurex.sdk.execution.hosts.v1.GetMarketRequest
import io.plurex.sdk.execution.hosts.v1.Host as HostP
import io.plurex.sdk.execution.hosts.v1.HostCapabilities
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.ListHostsRequest
import io.plurex.sdk.execution.hosts.v1.ListMarketsRequest
import io.plurex.sdk.execution.hosts.v1.Market as MarketP
import io.plurex.sdk.execution.hosts.v1.getMarketResponse
import io.plurex.sdk.execution.hosts.v1.listHostsResponse
import io.plurex.sdk.execution.hosts.v1.listMarketsResponse
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * Tests what a remote host does itself: which credentials it refuses, and what it does when a host
 * or a market is sent without something the contract requires. The tests of `gateway` run the whole
 * conformance suite over its calls, through a gateway.
 */
class RemoteExecutionHostTest {
  /** A channel with no server, so a call that is sent fails with UNAVAILABLE. */
  private val nobody: ManagedChannel = InProcessChannelBuilder.forName("nobody-serves-this").build()

  private fun hostTaking(vararg types: CredentialType): Host =
      HostP.newBuilder()
          .setId("paper-bybit")
          .setProviderId("plurex-paper")
          .setPaper(HostP.Paper.newBuilder().setModelHostId("bybit"))
          .setCapabilities(HostCapabilities.getDefaultInstance())
          .addAllSupportedCredentialTypes(types.map { it.toContract() })
          .addVenueIds("bybit")
          .build()
          .toModel()

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  private var server: Server? = null
  private var channel: ManagedChannel? = null

  /** A server of the contract that lists [hosts], and lists [markets] for any host. */
  private fun serving(
      hosts: List<HostP> = emptyList(),
      markets: List<MarketP> = emptyList(),
  ): ManagedChannel {
    val name = InProcessServerBuilder.generateName()
    server =
        InProcessServerBuilder.forName(name)
            .addService(
                object : HostServiceCoroutineImplBase() {
                  override suspend fun listHosts(request: ListHostsRequest) = listHostsResponse {
                    items += hosts
                  }

                  override suspend fun listMarkets(request: ListMarketsRequest) =
                      listMarketsResponse {
                        items += markets
                      }

                  override suspend fun getMarket(request: GetMarketRequest) = getMarketResponse {
                    market = markets.first()
                  }
                })
            .build()
            .start()
    return InProcessChannelBuilder.forName(name).build().also { channel = it }
  }

  private fun failureOf(call: suspend () -> Any?): ExecutionHostException =
      runCatching { runBlocking { call() } }.exceptionOrNull() as ExecutionHostException

  @AfterEach
  fun stop() {
    nobody.shutdownNow()
    channel?.shutdownNow()
    server?.shutdownNow()
  }

  @Test
  fun `a market is read with the venue it trades on and its status, as the server sent them`() {
    runBlocking {
      val fake = FakeExecutionHost()
      val sent =
          listOf(
              FakeExecutionHost.SPOT_MARKET,
              FakeExecutionHost.PERP_MARKET.copy(
                  venueId = "another-venue",
                  status = MarketStatus.ClosingOnly,
                  untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily),
              FakeExecutionHost.INVERSE_MARKET.copy(
                  status = MarketStatus.Other("PreLaunch"),
                  untradedClosedOrdersListed = UntradedClosedOrdersListed.Never))
      val host = RemoteExecutionHost(serving(markets = sent.map { it.toContract() }), fake.host)

      assertThat(host.listMarkets().items).isEqualTo(sent)
      assertThat(host.getMarket(FakeExecutionHost.SPOT)).isEqualTo(sent.first())
    }
  }

  @Test
  fun `a market sent without what the contract requires cannot be used, and says what it lacks`() {
    val whole = FakeExecutionHost.SPOT_MARKET.toContract()
    fun over(market: MarketP) =
        RemoteExecutionHost(serving(markets = listOf(market)), FakeExecutionHost().host)

    val noVenue = over(whole.toBuilder().clearVenueId().build())
    for (failure in
        listOf(
            failureOf { noVenue.listMarkets() },
            failureOf { noVenue.getMarket(FakeExecutionHost.SPOT) })) {
      assertThat(failure.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
      assertThat(failure.error.message)
          .isEqualTo(
              "A market that the host fake lists cannot be used: " +
                  "The market BTCUSDT names no venue it trades on")
    }

    val noStatus = over(whole.toBuilder().clearStatus().build())
    for (failure in
        listOf(
            failureOf { noStatus.listMarkets() },
            failureOf { noStatus.getMarket(FakeExecutionHost.SPOT) })) {
      assertThat(failure.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
      assertThat(failure.error.message)
          .isEqualTo(
              "A market that the host fake lists cannot be used: MarketStatus.status is not set")
    }

    val noListing = over(whole.toBuilder().clearUntradedClosedOrdersListed().build())
    for (failure in
        listOf(
            failureOf { noListing.listMarkets() },
            failureOf { noListing.getMarket(FakeExecutionHost.SPOT) })) {
      assertThat(failure.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
      assertThat(failure.error.message)
          .isEqualTo(
              "A market that the host fake lists cannot be used: " +
                  "UntradedClosedOrdersListed.listed is not set")
    }
  }

  @Test
  fun `a host listed without the venues its markets trade on cannot be used, and none is offered`() {
    val whole = FakeExecutionHost().host.toContract()
    val listed = RemoteProvider(serving(hosts = listOf(whole)))
    assertThat(runBlocking { listed.hosts() }.map { it.host.venueIds })
        .containsExactly(listOf(FakeExecutionHost.VENUE_ID))

    val without = whole.toBuilder().clearVenueIds().build()
    val failure = failureOf { RemoteProvider(serving(listOf(whole, without))).hosts() }

    assertThat(failure.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(failure.error.message)
        .isEqualTo(
            "The host fake, as the server lists it, cannot be used: " +
                "The host fake names no venue its markets trade on")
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
    assertThat(codeOf { RemoteProvider(nobody).hosts() }).isEqualTo(ErrorCodes.UNAVAILABLE)
  }
}
