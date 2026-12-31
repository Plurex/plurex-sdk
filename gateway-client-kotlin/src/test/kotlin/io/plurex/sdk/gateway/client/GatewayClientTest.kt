package io.plurex.sdk.gateway.client

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNull
import com.google.protobuf.Any
import com.google.protobuf.duration
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.protobuf.StatusProto
import io.plurex.sdk.common.v1.Credential
import io.plurex.sdk.common.v1.InstrumentKt.perp
import io.plurex.sdk.common.v1.errorDetail
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.ListHostsRequest
import io.plurex.sdk.execution.hosts.v1.ListHostsResponse
import io.plurex.sdk.execution.hosts.v1.ListWalletsRequest
import io.plurex.sdk.execution.hosts.v1.ListWalletsResponse
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listHostsResponse
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsResponse
import io.plurex.sdk.execution.hosts.v1.wallet
import io.plurex.sdk.execution.venues.v1.ListFundingPeriodsRequest
import io.plurex.sdk.execution.venues.v1.ListFundingPeriodsResponse
import io.plurex.sdk.execution.venues.v1.PriceKind
import io.plurex.sdk.execution.venues.v1.fundingPeriod
import io.plurex.sdk.execution.venues.v1.listFundingPeriodsRequest
import io.plurex.sdk.execution.venues.v1.listFundingPeriodsResponse
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class GatewayClientTest {
  /** The credential each call arrived with, by method; null where a call carried none. */
  private val credentials = mutableMapOf<String, Credential?>()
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
            .addService(Accounts())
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
  fun `a paper account is funded with its own key`() = runBlocking {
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
  fun `a venue is called without a credential, or with the one it takes`() = runBlocking {
    client.venues.listVenues(io.plurex.sdk.execution.venues.v1.listVenuesRequest {})
    assertThat(credentials.getValue("ListVenues")).isNull()

    client.venue("bybit").listVenues(io.plurex.sdk.execution.venues.v1.listVenuesRequest {})
    assertThat(credentials.getValue("ListVenues")).isNull()

    client.venue("bybit", live).listVenues(io.plurex.sdk.execution.venues.v1.listVenuesRequest {})
    assertThat(credentials.getValue("ListVenues")!!.apiKey.key).isEqualTo("live-public")
  }

  @Test
  fun `a venue's client names its venue in a request, and refuses one that names another`() =
      runBlocking {
        val request =
            io.plurex.sdk.execution.venues.v1.subscribeToPricesRequest {
              instruments += instrument { base = "BTC" }
            }
        val prices = client.venue("bybit", live).subscribeToPrices(request).toList()
        assertThat(prices.single().instrument.base).isEqualTo("BTC")
        assertThat(credentials.getValue("SubscribeToPrices")!!.apiKey.key).isEqualTo("live-public")

        val another = request.toBuilder().setVenueId("valr").build()
        val refused = runCatching { client.venue("bybit").subscribeToPrices(another).toList() }
        assertThat(refused.exceptionOrNull()!!.message)
            .isEqualTo("The request names the venue valr, not bybit")
      }

  @Test
  fun `a coin named in another script is sent and read`() = runBlocking {
    val chinese =
        io.plurex.sdk.common.v1.instrument {
          base = "币安人生"
          quote = "USDT"
          spot = io.plurex.sdk.common.v1.InstrumentKt.spot {}
        }

    val prices =
        client.venues
            .subscribeToPrices(
                io.plurex.sdk.execution.venues.v1.subscribeToPricesRequest {
                  venueId = "bybit"
                  instruments += chinese
                })
            .toList()

    assertThat(prices.map { it.instrument.base }).containsExactly("币安人生")
  }

  @Test
  fun `the asset catalogue is asked with no credential`() = runBlocking {
    val found =
        client.assets.findAsset(
            io.plurex.sdk.assets.v1.findAssetRequest {
              hostId = "bybit"
              name = "RAYDIUM"
            })
    assertThat(found.asset.id).isEqualTo("RAY")
    assertThat(credentials.getValue("FindAsset")).isNull()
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
  }

  @Test
  fun `a paper key is a kind of its own and is equal to no other kind`() {
    val same = ApiKeyCredential("bybit-paper", "plxp_abc", "paper-secret")

    assertThat("$paper").isEqualTo("PaperApiKeyCredential(bybit-paper, plxp_abc, ***)")
    assertThat<AccountCredential>(paper).isNotEqualTo(same)
    assertThat(paper.hashCode()).isNotEqualTo(same.hashCode())
  }

  @Test
  fun `the error of a failed call is read from its status, with how long to wait and what it is of`() {
    val refusal = errorDetail {
      code = ErrorCodes.RATE_LIMITED
      message = "Too many requests"
      retryAfter = duration { seconds = 9 }
      instruments += instrument {
        base = "BTC"
        quote = "USDT"
        perp = perp {}
      }
    }
    val status =
        com.google.rpc.Status.newBuilder()
            .setCode(Status.Code.RESOURCE_EXHAUSTED.value())
            .addDetails(Any.pack(refusal))
            .build()

    val read = StatusProto.toStatusException(status).errorDetail

    assertThat(read).isEqualTo(refusal)
    assertThat(read!!.retryAfter.seconds).isEqualTo(9)
    assertThat(read.instrumentsList.single().hasPerp()).isEqualTo(true)
  }

  @Test
  fun `a funding period says which kind of price it was settled at`() = runBlocking {
    val listed = client.venues.listFundingPeriods(listFundingPeriodsRequest { venueId = "bybit" })

    assertThat(listed.itemsList.single().settlementPriceKind).isEqualTo(PriceKind.PRICE_KIND_MARK)
  }

  private class Accounts : AccountServiceCoroutineImplBase() {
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

    override suspend fun listFundingPeriods(
        request: ListFundingPeriodsRequest
    ): ListFundingPeriodsResponse = listFundingPeriodsResponse {
      items += fundingPeriod {
        rate = "0.0001"
        settlementPrice = "50010"
        settlementPriceKind = PriceKind.PRICE_KIND_MARK
      }
    }

    override fun subscribeToPrices(
        request: io.plurex.sdk.execution.venues.v1.SubscribeToPricesRequest
    ): kotlinx.coroutines.flow.Flow<io.plurex.sdk.execution.venues.v1.SubscribeToPricesResponse> =
        kotlinx.coroutines.flow.flowOf(
            io.plurex.sdk.execution.venues.v1.subscribeToPricesResponse {
              check(request.venueId == "bybit")
              instrument = request.getInstruments(0)
            })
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
