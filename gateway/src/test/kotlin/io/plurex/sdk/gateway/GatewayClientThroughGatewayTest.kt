package io.plurex.sdk.gateway

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import io.grpc.Status
import io.grpc.StatusException
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.conformance.FakeExecutionVenue
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.GetOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.Host
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.InstrumentType
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.Market
import io.plurex.sdk.execution.hosts.v1.MarketStatus
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.OrderSide
import io.plurex.sdk.execution.hosts.v1.OrderState
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse
import io.plurex.sdk.execution.hosts.v1.cancelOrderRequest
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.getOrderRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listMarketsRequest
import io.plurex.sdk.execution.hosts.v1.listOpenOrdersRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.execution.hosts.v1.subscribeToOrdersRequest
import io.plurex.sdk.execution.venues.v1.MarketStatus as VenueMarketStatus
import io.plurex.sdk.execution.venues.v1.getMarketRequest as getVenueMarketRequest
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.gateway.client.ApiKeyCredential
import io.plurex.sdk.gateway.client.ErrorCodes
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import io.plurex.sdk.gateway.client.errorDetail
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * The Kotlin client against a gateway, with the calls a program makes as `GatewayExamples` in the
 * client's tests writes them.
 */
class GatewayClientThroughGatewayTest {
  private val fake = FakeExecutionHost()
  private val gateway = InProcessGateway(fake)
  private val client = GatewayClient(gateway.channel)
  private val account = client.account(ApiKeyCredential(FakeExecutionHost.ID, "key", "secret"))

  private val btcSpot = instrument {
    base = "BTC"
    quote = "USDT"
    spot = InstrumentKt.spot {}
  }

  @AfterEach
  fun stop() {
    gateway.close()
  }

  @Test
  fun `the hosts and a host's markets are discovered, page by page`() = runBlocking {
    val hosts = mutableListOf<Host>()
    var cursor: String? = null
    do {
      val page = client.hosts.listHosts(listHostsRequest { cursor?.let { this.cursor = it } })
      hosts += page.itemsList
      cursor = if (page.hasNextCursor()) page.nextCursor else null
    } while (cursor != null)
    assertThat(hosts).containsExactly(fake.host.toContract())
    assertThat(hosts.single().kindCase).isEqualTo(Host.KindCase.EXCHANGE)

    val markets = mutableListOf<Market>()
    var pages = 0
    do {
      val page =
          client.hosts.listMarkets(
              listMarketsRequest {
                hostId = hosts.single().id
                types += InstrumentType.INSTRUMENT_TYPE_SPOT
                types += InstrumentType.INSTRUMENT_TYPE_PERP
                cursor?.let { this.cursor = it }
              })
      pages++
      markets += page.itemsList
      cursor = if (page.hasNextCursor()) page.nextCursor else null
    } while (cursor != null)
    assertThat(pages).isEqualTo(2)
    assertThat(markets)
        .containsExactly(
            FakeExecutionHost.SPOT_MARKET.toContract(), FakeExecutionHost.PERP_MARKET.toContract())

    val one =
        client.hosts.getMarket(
            getMarketRequest {
              hostId = FakeExecutionHost.ID
              instrument = btcSpot
            })
    assertThat(one.market.orderTypes.limit.price.increment).isEqualTo("0.01")
  }

  @Test
  fun `a host's market names its venue, whose market of the same instrument is found where the venue is mounted`() {
    runBlocking {
      suspend fun GatewayClient.hostMarket(): Market =
          hosts
              .getMarket(
                  getMarketRequest {
                    hostId = FakeExecutionHost.ID
                    instrument = btcSpot
                  })
              .market
      suspend fun GatewayClient.venueIds(): List<String> =
          venues.listVenues(listVenuesRequest {}).itemsList.map { it.id }

      // A gateway with the host's plugin alone lists no venue, and the market still names its own.
      val alone = client.hostMarket()
      assertThat(client.hosts.listHosts(listHostsRequest {}).itemsList.single().venueIdsList)
          .containsExactly(FakeExecutionVenue.ID)
      assertThat(alone.venueId).isEqualTo(FakeExecutionVenue.ID)
      assertThat(alone.status.statusCase).isEqualTo(MarketStatus.StatusCase.OPEN)
      assertThat(client.venueIds()).isEmpty()

      InProcessGateway(FakeExecutionHost(), venues = listOf(FakeExecutionVenue())).use { both ->
        val beside = GatewayClient(both.channel)
        val hostMarket = beside.hostMarket()
        assertThat(beside.venueIds()).containsExactly(hostMarket.venueId)

        val venueMarket =
            beside.venues
                .getMarket(
                    getVenueMarketRequest {
                      venueId = hostMarket.venueId
                      instrument = hostMarket.instrument
                    })
                .market

        assertThat(venueMarket.instrument).isEqualTo(hostMarket.instrument)
        assertThat(venueMarket.status.statusCase).isEqualTo(VenueMarketStatus.StatusCase.TRADING)
      }
    }
  }

  @Test
  fun `an order is placed, followed on the stream, read, listed and cancelled`() = runBlocking {
    val stream = mutableListOf<SubscribeToOrdersResponse>()
    val following = launch {
      account.subscribeToOrders(subscribeToOrdersRequest {}).take(3).toList(stream)
    }
    // The reset is the stream's first word: the order is placed once it has come.
    withTimeout(5_000) { while (stream.isEmpty()) kotlinx.coroutines.delay(10) }

    val placed =
        account
            .submitOrder(
                submitOrderRequest {
                  order = newOrder {
                    instrument = btcSpot
                    side = OrderSide.ORDER_SIDE_BUY
                    reduceOnly = false
                    clientOrderId = "grid-buy-0041"
                    limit =
                        NewOrderKt.limit {
                          size = "0.010"
                          price = "48000.5"
                          timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
                          postOnly = false
                        }
                  }
                })
            .order
    assertThat(placed.limit.size).isEqualTo("0.010")
    assertThat(placed.clientOrderId).isEqualTo("grid-buy-0041")

    val read =
        account
            .getOrder(
                getOrderRequest {
                  byClientOrderId =
                      GetOrderRequestKt.byClientOrderId { clientOrderId = "grid-buy-0041" }
                })
            .order
    assertThat(read.id).isEqualTo(placed.id)
    assertThat(read.state).isEqualTo(OrderState.ORDER_STATE_LIVE)
    val open =
        account
            .listOpenOrders(listOpenOrdersRequest { global = ListOpenOrdersRequestKt.global {} })
            .itemsList
    assertThat(open.map { it.id }).containsExactly(placed.id)

    account.cancelOrder(
        cancelOrderRequest { byId = CancelOrderRequestKt.byId { orderId = placed.id } })

    withTimeout(5_000) { following.join() }
    assertThat(stream.first().hasReset()).isTrue()
    assertThat(stream.first().reset.ordersList).isEmpty()
    assertThat(stream.drop(1).map { it.update.order.id }).containsExactly(placed.id, placed.id)
    assertThat(stream.last().update.order.state).isEqualTo(OrderState.ORDER_STATE_CANCELLED)
    assertThat(account.listWallets(listWalletsRequest {}).itemsList.map { it.asset }.isEmpty())
        .isFalse()
  }

  @Test
  fun `the gateway refuses a broken request as the client does before sending it`() {
    val broken = submitOrderRequest { order = newOrder { instrument = btcSpot } }

    val byClient =
        runCatching { runBlocking { account.submitOrder(broken) } }.exceptionOrNull()
            as StatusException
    val byGateway =
        runCatching { runBlocking { gateway.account(fake.account).submitOrder(broken) } }
            .exceptionOrNull() as StatusException

    assertThat(byGateway.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    assertThat(byGateway.status.code).isEqualTo(byClient.status.code)
    assertThat(byGateway.errorDetail!!.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(byGateway.errorDetail).isEqualTo(byClient.errorDetail)
    assertThat(byGateway.status.description).isEqualTo(byClient.status.description)
    assertThat(gateway.onHostThread { fake.submitted.toList() }).isEmpty()
  }

  @Test
  fun `a paper key is refused by a host that takes an exchange's, through the client too`() {
    val paper = client.account(PaperApiKeyCredential(FakeExecutionHost.ID, "plxp_key", "secret"))

    val refused =
        runCatching { runBlocking { paper.listWallets(listWalletsRequest {}) } }.exceptionOrNull()
            as StatusException

    assertThat(refused.status.code).isEqualTo(Status.Code.UNAUTHENTICATED)
    assertThat(refused.errorDetail!!.code).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
  }
}
