package io.plurex.sdk.gateway.client

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.plurex.sdk.common.v1.Credential
import io.plurex.sdk.common.v1.InstrumentKt
import io.plurex.sdk.common.v1.OrderSide
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.ListHostsRequest
import io.plurex.sdk.execution.hosts.v1.ListHostsResponse
import io.plurex.sdk.execution.hosts.v1.ListWalletsRequest
import io.plurex.sdk.execution.hosts.v1.ListWalletsResponse
import io.plurex.sdk.execution.hosts.v1.MarketOrderTif
import io.plurex.sdk.execution.hosts.v1.NewOrder
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.SubmitOrderRequest
import io.plurex.sdk.execution.hosts.v1.SubmitOrderResponse
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listHostsResponse
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsResponse
import io.plurex.sdk.execution.hosts.v1.marketSizing
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.execution.hosts.v1.submitOrderResponse
import io.plurex.sdk.execution.hosts.v1.wallet
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class GatewayClientTest {
  /** The credential each call arrived with, by method; null where a call carried none. */
  private val credentials = mutableMapOf<String, Credential?>()
  /** The orders the gateway was asked to place. */
  private val submitted = mutableListOf<NewOrder>()
  private val paper = PaperApiKeyCredential("bybit-paper", "plxp_abc", "paper-secret")
  private val live = ApiKeyCredential("bybit", "live-public", "live-secret")
  private lateinit var server: Server
  private lateinit var channel: ManagedChannel
  private lateinit var client: GatewayClient

  @BeforeEach
  fun start() {
    val name = InProcessServerBuilder.generateName()
    server =
        InProcessServerBuilder.forName(name)
            .directExecutor()
            .addService(Accounts(submitted))
            .addService(Hosts())
            .addService(Venues())
            .addService(Assets())
            .addService(
                object :
                    io.plurex.sdk.paper.v1.PaperAccountServiceGrpcKt.PaperAccountServiceCoroutineImplBase() {
                  override suspend fun deposit(
                      request: io.plurex.sdk.paper.v1.DepositRequest
                  ): io.plurex.sdk.paper.v1.DepositResponse =
                      io.plurex.sdk.paper.v1.depositResponse {
                        wallet =
                            io.plurex.sdk.execution.hosts.v1.wallet {
                              asset = request.amount.asset
                              total = request.amount.value
                              available = request.amount.value
                            }
                      }
                })
            .intercept(
                object : ServerInterceptor {
                  override fun <Q, R> interceptCall(
                      call: ServerCall<Q, R>,
                      headers: Metadata,
                      next: ServerCallHandler<Q, R>,
                  ): ServerCall.Listener<Q> {
                    credentials[call.methodDescriptor.bareMethodName!!] =
                        headers.get(GatewayClient.CREDENTIAL)?.let(Credential::parseFrom)
                    return next.startCall(call, headers)
                  }
                })
            .build()
            .start()
    channel = InProcessChannelBuilder.forName(name).directExecutor().build()
    client = GatewayClient(channel)
  }

  @AfterEach
  fun stop() {
    channel.shutdownNow()
    server.shutdownNow()
  }

  @Test
  fun `an account call carries its credential in the metadata`() = runBlocking {
    val wallets = client.account(paper).listWallets(listWalletsRequest {})

    assertThat(wallets.itemsList.map { it.asset }).containsExactly("USDT")
    val sent = credentials.getValue("ListWallets")!!
    assertThat(sent.providerId).isEqualTo("bybit-paper")
    assertThat(sent.hasApiKey()).isFalse()
    assertThat(sent.paperApiKey.key).isEqualTo("plxp_abc")
    assertThat(sent.paperApiKey.secret).isEqualTo("paper-secret")
  }

  @Test
  fun `a paper account is funded with its own key, and a request that breaks a rule is refused`() =
      runBlocking {
        val funded =
            client
                .paperAccount(paper)
                .deposit(
                    io.plurex.sdk.paper.v1.depositRequest {
                      amount =
                          io.plurex.sdk.common.v1.assetValue {
                            asset = "USDT"
                            value = "1000"
                          }
                    })

        assertThat(funded.wallet.total).isEqualTo("1000")
        assertThat(credentials.getValue("Deposit")!!.paperApiKey.key).isEqualTo("plxp_abc")

        val refused =
            runCatching {
                  client.paperAccount(paper).deposit(io.plurex.sdk.paper.v1.depositRequest {})
                }
                .exceptionOrNull() as StatusException

        assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
      }

  @Test
  fun `each account is called with its own credential`() = runBlocking {
    val onPaper = client.account(paper)
    val onLive = client.account(live)

    onLive.listWallets(listWalletsRequest {})
    assertThat(credentials.getValue("ListWallets")!!.providerId).isEqualTo("bybit")
    assertThat(credentials.getValue("ListWallets")!!.apiKey.key).isEqualTo("live-public")
    onPaper.listWallets(listWalletsRequest {})
    assertThat(credentials.getValue("ListWallets")!!.providerId).isEqualTo("bybit-paper")
  }

  @Test
  fun `a call that is not an account's carries no credential`() = runBlocking {
    client.account(live).listWallets(listWalletsRequest {})

    val hosts = client.hosts.listHosts(listHostsRequest {})

    assertThat(hosts.itemsList.map { it.id }).containsExactly("bybit")
    assertThat(credentials.getValue("ListHosts")).isNull()
  }

  @Test
  fun `a request that needs no credential is held to the rules too`() = runBlocking {
    val refused =
        runCatching {
              client.hosts.listMarkets(io.plurex.sdk.execution.hosts.v1.listMarketsRequest {})
            }
            .exceptionOrNull() as StatusException

    assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    assertThat(refused.errorDetail!!.issuesList.map { it.path }).containsExactly("host_id")
  }

  @Test
  fun `a venue is called without a credential, or with the one it takes`() = runBlocking {
    client.venues.listVenues(io.plurex.sdk.execution.venues.v1.listVenuesRequest {})
    assertThat(credentials.getValue("ListVenues")).isNull()

    client.venues(live).listVenues(io.plurex.sdk.execution.venues.v1.listVenuesRequest {})
    assertThat(credentials.getValue("ListVenues")!!.apiKey.key).isEqualTo("live-public")
  }

  @Test
  fun `the asset catalogue is asked with no credential, and held to the rules`() = runBlocking {
    val found =
        client.assets.findAsset(
            io.plurex.sdk.assets.v1.findAssetRequest {
              hostId = "bybit"
              name = "RAYDIUM"
            })
    assertThat(found.asset.id).isEqualTo("RAY")
    assertThat(credentials.getValue("FindAsset")).isNull()

    val refused =
        runCatching {
              client.assets.findName(
                  io.plurex.sdk.assets.v1.findNameRequest {
                    hostId = "bybit"
                    assetId = "RAY"
                  })
            }
            .exceptionOrNull() as StatusException
    assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    // The fake gateway has no FindName: the refusal is the client's own, with the rule broken.
    assertThat(refused.errorDetail!!.issuesList.map { it.path }).containsExactly("type")
  }

  @Test
  fun `a stream that names no market is refused here and the gateway is not asked`() = runBlocking {
    val refused =
        runCatching {
              client.venues
                  .subscribeToPrices(
                      io.plurex.sdk.execution.venues.v1.subscribeToPricesRequest {
                        venueId = "bybit"
                        kind = io.plurex.sdk.execution.venues.v1.PriceKind.PRICE_KIND_MARK
                      })
                  .collect {}
            }
            .exceptionOrNull() as StatusException

    assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    assertThat(refused.errorDetail!!.issuesList.map { it.path }).containsExactly("instruments")
  }

  @Test
  fun `a request that breaks the contract's rules is refused here and the gateway is not asked`() =
      runBlocking {
        val account = client.account(live)
        val order = newOrder {
          instrument = instrument {
            base = "BTC"
            quote = "USDT"
            spot = InstrumentKt.spot {}
          }
          side = OrderSide.ORDER_SIDE_BUY
          market =
              NewOrderKt.market {
                sizing = marketSizing { size = "0.01" }
                timeInForce = MarketOrderTif.MARKET_ORDER_TIF_IOC
              }
        }

        val refused =
            runCatching { account.submitOrder(submitOrderRequest { this.order = order }) }
                .exceptionOrNull() as StatusException

        assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(refused.status.description).isEqualTo("order.reduce_only: value is required")
        val error = refused.errorDetail!!
        assertThat(error.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
        assertThat(error.issuesList.map { it.path to it.message })
            .isEqualTo(listOf("order.reduce_only" to "value is required"))
        assertThat(submitted).isEmpty()
        // Not even the call was opened, so the credential was not sent.
        assertThat(credentials.keys).isEmpty()
      }

  @Test
  fun `a credential does not print its secret`() {
    assertThat("$live").isEqualTo("ApiKeyCredential(bybit, live-public, ***)")
    assertThat(live).isEqualTo(ApiKeyCredential("bybit", "live-public", "live-secret"))
    assertThat(live.hashCode())
        .isEqualTo(ApiKeyCredential("bybit", "live-public", "live-secret").hashCode())
    assertThat(live).isNotEqualTo(ApiKeyCredential("valr", "live-public", "live-secret"))
    assertThat(live).isNotEqualTo(ApiKeyCredential("bybit", "other", "live-secret"))
    assertThat(live).isNotEqualTo(ApiKeyCredential("bybit", "live-public", "other"))
    assertThat(live).isNotEqualTo("bybit")
  }

  @Test
  fun `a key's passphrase is sent where it has one and is part of what it is`() = runBlocking {
    val withPassphrase = ApiKeyCredential("okx", "live-public", "live-secret", "open sesame")

    client.account(withPassphrase).listWallets(listWalletsRequest {})

    assertThat(credentials.getValue("ListWallets")!!.apiKey.passphrase).isEqualTo("open sesame")
    client.account(live).listWallets(listWalletsRequest {})
    assertThat(credentials.getValue("ListWallets")!!.apiKey.hasPassphrase()).isFalse()
    assertThat(withPassphrase)
        .isNotEqualTo(ApiKeyCredential("okx", "live-public", "live-secret", "other"))
    assertThat("$withPassphrase").isEqualTo("ApiKeyCredential(okx, live-public, ***)")
    assertThat(runCatching { ApiKeyCredential("okx", "k", "s", " ") }.isFailure).isTrue()
  }

  @Test
  fun `a paper key is a kind of its own and is known by its prefix`() {
    val same = ApiKeyCredential("bybit-paper", "plxp_abc", "paper-secret")

    assertThat("$paper").isEqualTo("PaperApiKeyCredential(bybit-paper, plxp_abc, ***)")
    assertThat<AccountCredential>(paper).isNotEqualTo(same)
    assertThat(paper.hashCode()).isNotEqualTo(same.hashCode())
    assertThat(
            runCatching { PaperApiKeyCredential("bybit-paper", "live-public", "live-secret") }
                .isFailure)
        .isTrue()
  }

  @Test
  fun `a credential names its provider and has both halves of its key`() {
    assertThat(runCatching { ApiKeyCredential(" ", "public", "secret") }.isFailure).isTrue()
    assertThat(runCatching { ApiKeyCredential("bybit", "", "secret") }.isFailure).isTrue()
    assertThat(runCatching { ApiKeyCredential("bybit", "public", " ") }.isFailure).isTrue()
  }

  private class Accounts(private val submitted: MutableList<NewOrder>) :
      AccountServiceCoroutineImplBase() {
    override suspend fun submitOrder(request: SubmitOrderRequest): SubmitOrderResponse {
      submitted += request.order
      return submitOrderResponse {}
    }

    override suspend fun listWallets(request: ListWalletsRequest): ListWalletsResponse =
        listWalletsResponse {
          items += wallet {
            asset = "USDT"
            total = "100"
            available = "100"
          }
        }
  }

  private class Venues :
      io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineImplBase() {
    override suspend fun listVenues(
        request: io.plurex.sdk.execution.venues.v1.ListVenuesRequest
    ): io.plurex.sdk.execution.venues.v1.ListVenuesResponse =
        io.plurex.sdk.execution.venues.v1.listVenuesResponse {}

    override fun subscribeToPrices(
        request: io.plurex.sdk.execution.venues.v1.SubscribeToPricesRequest
    ): kotlinx.coroutines.flow.Flow<io.plurex.sdk.execution.venues.v1.SubscribeToPricesResponse> =
        kotlinx.coroutines.flow.emptyFlow()
  }

  private class Assets :
      io.plurex.sdk.assets.v1.AssetServiceGrpcKt.AssetServiceCoroutineImplBase() {
    override suspend fun findAsset(
        request: io.plurex.sdk.assets.v1.FindAssetRequest
    ): io.plurex.sdk.assets.v1.FindAssetResponse =
        io.plurex.sdk.assets.v1.findAssetResponse {
          asset =
              io.plurex.sdk.assets.v1.asset {
                id = "RAY"
                category = io.plurex.sdk.assets.v1.AssetCategory.ASSET_CATEGORY_CRYPTO
              }
        }
  }

  private class Hosts : HostServiceCoroutineImplBase() {
    override suspend fun listHosts(request: ListHostsRequest): ListHostsResponse =
        listHostsResponse {
          items += io.plurex.sdk.execution.hosts.v1.host { id = "bybit" }
        }
  }
}
