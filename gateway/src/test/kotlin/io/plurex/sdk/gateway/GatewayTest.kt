package io.plurex.sdk.gateway

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthCheckResponse.ServingStatus
import io.grpc.health.v1.HealthGrpc
import io.plurex.sdk.common.v1.Credential as CredentialP
import io.plurex.sdk.common.v1.InstrumentKt
import io.plurex.sdk.common.v1.OrderSide
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.conformance.FakeExecutionHost
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.contract.errorDetail
import io.plurex.sdk.execution.contract.grpcStatusOf
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.SubmitOrderRequest
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listMarketsRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.setMarketLeverageRequest
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.execution.hosts.v1.subscribeToOrdersRequest
import io.plurex.sdk.execution.hosts.v1.subscribeToTransactionsRequest
import io.plurex.sdk.execution.isAssetName
import java.math.BigDecimal
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

private const val SECRET = "s3cr3t-of-the-account"
private const val PASSPHRASE = "passphrase-of-the-account"

/** Tests the gateway as a program uses it, with only the stubs that protoc generates. */
class GatewayTest {
  private val exchange = ScriptedHost("exchange", listOf(CredentialType.API_KEY))
  private val paper =
      ScriptedHost(
          "exchange-paper", listOf(CredentialType.PAPER_API_KEY), HostKind.Paper("exchange"))
  private val gateway = InProcessGateway(exchange, paper)

  private val live = Credential.ApiKey("exchange", "live-key", SECRET, PASSPHRASE)
  private val simulated = Credential.PaperApiKey("exchange-paper", "plxp_key", SECRET)

  private val restingBid: SubmitOrderRequest = submitOrderRequest {
    order = newOrder {
      instrument = instrument {
        base = "BTC"
        quote = "USDT"
        spot = InstrumentKt.spot {}
      }
      side = OrderSide.ORDER_SIDE_BUY
      reduceOnly = false
      limit =
          NewOrderKt.limit {
            size = "0.001"
            price = "50000"
            timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
            postOnly = false
          }
    }
  }

  /** One call of each kind, a read, a command and a stream, made on [account]. */
  private fun calls(account: AccountServiceCoroutineStub): Map<String, suspend () -> Any?> =
      mapOf(
          "a read" to { account.listWallets(listWalletsRequest {}) },
          "a command" to { account.submitOrder(restingBid) },
          "a stream" to { account.subscribeToOrders(subscribeToOrdersRequest {}).toList() },
      )

  /** All the text in a failed call, from every place that can hold some. */
  private fun said(failure: StatusException): String =
      "$failure ${failure.status.description} ${failure.errorDetail()} ${failure.trailers}"

  @AfterEach
  fun stop() {
    gateway.close()
  }

  // The credential.

  @Test
  fun `a call with no credential is refused and reaches no host`() {
    for ((what, call) in calls(gateway.anonymous)) {
      assertThat(refusalOf(call), name = what)
          .isEqualTo(Refusal(Status.Code.UNAUTHENTICATED, ErrorCodes.INVALID_CREDENTIAL))
    }
    assertThat(exchange.reached + paper.reached).isEmpty()
  }

  @Test
  fun `a credential that cannot be read is refused and reaches no host`() {
    val contract = live.toContract()
    val unreadable =
        mapOf(
            "not a message" to gateway.sending(byteArrayOf(-1, -1, -1, -1)),
            "nothing" to gateway.sending(byteArrayOf()),
            "no key" to
                gateway.sending(
                    contract
                        .toBuilder()
                        .setApiKey(contract.apiKey.toBuilder().clearKey())
                        .build()
                        .toByteArray()),
            "no secret" to
                gateway.sending(
                    contract
                        .toBuilder()
                        .setApiKey(contract.apiKey.toBuilder().clearSecret())
                        .build()
                        .toByteArray()),
            "no kind" to gateway.sending(contract.toBuilder().clearApiKey().build().toByteArray()),
            "a blank secret" to
                gateway.sending(
                    contract
                        .toBuilder()
                        .setApiKey(contract.apiKey.toBuilder().setSecret("  "))
                        .build()
                        .toByteArray()),
            "a paper key that does not start as one" to
                gateway.sending(
                    CredentialP.newBuilder()
                        .setProviderId("exchange-paper")
                        .setPaperApiKey(
                            CredentialP.PaperApiKey.newBuilder().setKey("key").setSecret(SECRET))
                        .build()
                        .toByteArray()),
            "two credentials" to gateway.sending(contract.toByteArray(), contract.toByteArray()),
        )
    for ((how, account) in unreadable) {
      for ((what, call) in calls(account)) {
        val failure = failureOf(call)
        assertThat(failure, name = "$how, $what").isNotNull()
        assertThat(
                Refusal(failure!!.status.code, failure.errorDetail()?.code), name = "$how, $what")
            .isEqualTo(Refusal(Status.Code.UNAUTHENTICATED, ErrorCodes.INVALID_CREDENTIAL))
        assertThat(said(failure), name = "$how, $what").doesNotContain(SECRET)
        assertThat(said(failure), name = "$how, $what").doesNotContain(PASSPHRASE)
      }
    }
    assertThat(exchange.reached + paper.reached).isEmpty()
  }

  @Test
  fun `a credential of a provider that has no host on the gateway is not found and reaches no host`() {
    val elsewhere = gateway.account(Credential.ApiKey("elsewhere", "live-key", SECRET))

    for ((what, call) in calls(elsewhere)) {
      val failure = failureOf(call)!!
      assertThat(Refusal(failure.status.code, failure.errorDetail()?.code), name = what)
          .isEqualTo(Refusal(Status.Code.NOT_FOUND, ErrorCodes.NOT_FOUND))
      assertThat(said(failure), name = what).doesNotContain(SECRET)
    }
    assertThat(exchange.reached + paper.reached).isEmpty()
  }

  @Test
  fun `a paper key never reaches a host that takes an exchange's key`() {
    val paperKeyForExchange = Credential.PaperApiKey("exchange", "plxp_key", SECRET)

    for ((what, call) in calls(gateway.account(paperKeyForExchange))) {
      val failure = failureOf(call)!!
      assertThat(Refusal(failure.status.code, failure.errorDetail()?.code), name = what)
          .isEqualTo(Refusal(Status.Code.UNAUTHENTICATED, ErrorCodes.INVALID_CREDENTIAL))
      assertThat(said(failure), name = what).doesNotContain(SECRET)
    }
    assertThat(exchange.reached + paper.reached).isEmpty()
  }

  @Test
  fun `an exchange's key never reaches a host that takes a paper key`() {
    val exchangeKeyForPaper = Credential.ApiKey("exchange-paper", "live-key", SECRET, PASSPHRASE)

    for ((what, call) in calls(gateway.account(exchangeKeyForPaper))) {
      val failure = failureOf(call)!!
      assertThat(Refusal(failure.status.code, failure.errorDetail()?.code), name = what)
          .isEqualTo(Refusal(Status.Code.UNAUTHENTICATED, ErrorCodes.INVALID_CREDENTIAL))
      assertThat(said(failure), name = what).doesNotContain(SECRET)
      assertThat(said(failure), name = what).doesNotContain(PASSPHRASE)
    }
    assertThat(exchange.reached + paper.reached).isEmpty()
  }

  @Test
  fun `a call goes to the host of its credential's provider, with that credential, and to no other`() {
    runBlocking {
      gateway.account(live).listWallets(listWalletsRequest {})
      assertThat(exchange.reached).containsExactly(live)
      assertThat(paper.reached).isEmpty()

      gateway.account(simulated).listWallets(listWalletsRequest {})
      gateway.account(simulated).submitOrder(restingBid)
      assertThat(paper.reached).containsExactly(simulated, simulated)
      assertThat(exchange.reached).containsExactly(live)
    }
  }

  @Test
  fun `a call is routed by the provider a host declares, and not by the host's ID`() {
    val host = ScriptedHost("an-exchange", provider = "a-provider")
    val other = ScriptedHost("another-exchange")
    val ofProvider = Credential.ApiKey("a-provider", "live-key", SECRET)
    InProcessGateway(host, other).use { gateway ->
      runBlocking {
        val listed = gateway.hosts.listHosts(listHostsRequest {}).itemsList
        assertThat(listed.map { it.id to it.providerId })
            .containsExactly(
                "an-exchange" to "a-provider", "another-exchange" to "another-exchange")

        gateway.account(ofProvider).listWallets(listWalletsRequest {})
        assertThat(host.reached).containsExactly(ofProvider)

        val namingTheHost = gateway.account(Credential.ApiKey("an-exchange", "live-key", SECRET))
        assertThat(refusalOf { namingTheHost.listWallets(listWalletsRequest {}) })
            .isEqualTo(Refusal(Status.Code.NOT_FOUND, ErrorCodes.NOT_FOUND))
      }
      assertThat(host.reached).containsExactly(ofProvider)
      assertThat(other.reached).isEmpty()
    }
  }

  // The rules of a request.

  @Test
  fun `a request that breaks a rule is refused with each fault, before its host is called`() {
    val account = gateway.account(live)
    val noOrder = failureOf { account.submitOrder(submitOrderRequest {}) }!!
    assertThat(noOrder.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    assertThat(noOrder.errorDetail()!!.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(noOrder.errorDetail()!!.issues.map { it.path }).containsExactly("order")

    val bid = restingBid.order
    val twoFaults = submitOrderRequest {
      order =
          bid.toBuilder()
              .setInstrument(bid.instrument.toBuilder().setBase("btc"))
              .setLimit(bid.limit.toBuilder().setPrice("a lot"))
              .build()
    }
    val refused = failureOf { account.submitOrder(twoFaults) }!!
    assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    assertThat(refused.errorDetail()!!.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(refused.errorDetail()!!.issues.map { it.path }.toSet())
        .isEqualTo(setOf("order.instrument.base", "order.limit.price"))

    val leverage =
        failureOf { account.setMarketLeverage(setMarketLeverageRequest { leverage = "ten" }) }!!
    assertThat(leverage.errorDetail()!!.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(leverage.errorDetail()!!.issues.map { it.path }.toSet())
        .isEqualTo(setOf("instrument", "leverage"))
    // Leverage cannot be turned off by setting it, so a leverage of zero never reaches a host.
    val off =
        failureOf { account.setMarketLeverage(setMarketLeverageRequest { this.leverage = "0" }) }!!
    assertThat(off.errorDetail()!!.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(off.errorDetail()!!.issues.map { it.path }.toSet())
        .isEqualTo(setOf("instrument", "leverage"))

    assertThat(exchange.reached).isEmpty()
  }

  @Test
  fun `a request is held to its rules before its credential is looked at`() {
    assertThat(refusalOf { gateway.anonymous.submitOrder(submitOrderRequest {}) })
        .isEqualTo(Refusal(Status.Code.INVALID_ARGUMENT, ErrorCodes.VALIDATION_FAILED))
  }

  @Test
  fun `a provider's check of an asset's name is the contract's rule`() {
    val rules = ContractRules()
    // Checks every character of the scripts that a coin is likely to be named in. It does not check
    // all of Unicode, because the contract's rules run on a library with older Unicode tables, so
    // the two differ on letters added since.
    val apart =
        listOf(1..0xA9, 0x391..0x3C9, 0x400..0x4FF, 0x1100..0x11FF, 0x2000..0x206F)
            .plus(listOf(0x3000..0x30FF, 0x3131..0x318E, 0x4E00..0x9FCB, 0xAC00..0xD7A3))
            .plus(listOf(0xFF00..0xFFEF, 0x1F300..0x1F6FF))
            .flatten()
            .map { String(Character.toChars(it)) }
            .plus(listOf("币安人生", "币".repeat(32), "币".repeat(33), "BTC-X", "BTC\n"))
            .filter { name ->
              val broken =
                  rules.broken(
                      listMarketsRequest {
                        hostId = "exchange"
                        base = name
                      })
              broken.isEmpty() != isAssetName(name)
            }
    assertThat(apart.map { it.codePoints().toArray().joinToString { c -> "%04X".format(c) } })
        .isEmpty()
  }

  @Test
  fun `every asset a request names is held to the rule of an asset's name`() {
    val rules = ContractRules()
    fun broken(name: String) =
        listOf(
                listMarketsRequest {
                  hostId = "exchange"
                  base = name
                  quote = name
                },
                io.plurex.sdk.execution.venues.v1.listMarketsRequest {
                  venueId = "exchange"
                  base = name
                  quote = name
                },
                restingBid.order.instrument.toBuilder().setBase(name).setQuote(name).build())
            .map { request -> rules.broken(request).mapNotNull { it.path }.toSet() }

    assertThat(broken("币安人生").flatten()).isEmpty()
    assertThat(broken("btc")).isEqualTo(List(3) { setOf("base", "quote") })
  }

  @Test
  fun `a request for markets that breaks a rule is refused with each fault`() {
    val refused =
        failureOf {
          gateway.hosts.listMarkets(
              listMarketsRequest {
                base = "btc"
                search = ""
              })
        }!!

    assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    assertThat(refused.errorDetail()!!.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(refused.errorDetail()!!.issues.map { it.path }.toSet())
        .isEqualTo(setOf("host_id", "base", "search"))
    assertThat(refusalOf { gateway.hosts.getMarket(getMarketRequest { hostId = "exchange" }) })
        .isEqualTo(Refusal(Status.Code.INVALID_ARGUMENT, ErrorCodes.VALIDATION_FAILED))
  }

  @Test
  fun `a date that is no day is a request that cannot be read`() {
    val request = getMarketRequest {
      hostId = "exchange"
      instrument = instrument {
        base = "BTC"
        quote = "USDT"
        future = InstrumentKt.future { expiry = "2026-02-31" }
      }
    }

    assertThat(refusalOf { gateway.hosts.getMarket(request) })
        .isEqualTo(Refusal(Status.Code.INVALID_ARGUMENT, ErrorCodes.INVALID_REQUEST))
  }

  // The hosts.

  @Test
  fun `the hosts are listed in pages, in the order of their IDs`() {
    val hosts = listOf("c", "a", "e", "b", "d").map { ScriptedHost(it) }
    InProcessGateway(*hosts.toTypedArray(), hostsPageSize = 2).use { paged ->
      runBlocking {
        val first = paged.hosts.listHosts(listHostsRequest {})
        val second = paged.hosts.listHosts(listHostsRequest { cursor = first.nextCursor })
        val third = paged.hosts.listHosts(listHostsRequest { cursor = second.nextCursor })

        assertThat(listOf(first, second, third).map { page -> page.itemsList.map { it.id } })
            .containsExactly(listOf("a", "b"), listOf("c", "d"), listOf("e"))
        assertThat(first.hasNextCursor() && second.hasNextCursor()).isTrue()
        assertThat(third.hasNextCursor()).isFalse()
        assertThat(first.itemsList.first()).isEqualTo(hosts[1].host.toContract())
      }
      val notIssued =
          listOf(
              "nonsense",
              "3",
              // One cursor of the right form names a host that does not exist, and the other is
              // from another listing.
              ListingCursors("ListHosts", 1).encode("z"),
              ListingCursors("ListMarkets", 1).encode("a"),
          )
      for (cursor in notIssued) {
        assertThat(
                refusalOf { paged.hosts.listHosts(listHostsRequest { this.cursor = cursor }) },
                name = cursor)
            .isEqualTo(Refusal(Status.Code.INVALID_ARGUMENT, ErrorCodes.INVALID_REQUEST))
      }
    }
  }

  @Test
  fun `a host says what it is and what it takes`() = runBlocking {
    val listed = gateway.hosts.listHosts(listHostsRequest {})

    assertThat(listed.itemsList)
        .containsExactly(exchange.host.toContract(), paper.host.toContract())
    assertThat(listed.hasNextCursor()).isFalse()
    assertThat(listed.itemsList[1].paper.modelHostId).isEqualTo("exchange")
  }

  @Test
  fun `the markets of a host the gateway does not offer are not found`() {
    val spot = instrument {
      base = "BTC"
      quote = "USDT"
      spot = InstrumentKt.spot {}
    }
    assertThat(refusalOf { gateway.hosts.listMarkets(listMarketsRequest { hostId = "elsewhere" }) })
        .isEqualTo(Refusal(Status.Code.NOT_FOUND, ErrorCodes.NOT_FOUND))
    assertThat(
            refusalOf {
              gateway.hosts.getMarket(
                  getMarketRequest {
                    hostId = "elsewhere"
                    instrument = spot
                  })
            })
        .isEqualTo(Refusal(Status.Code.NOT_FOUND, ErrorCodes.NOT_FOUND))
    // The host itself refuses a market that it does not have.
    assertThat(
            refusalOf {
              gateway.hosts.getMarket(
                  getMarketRequest {
                    hostId = "exchange"
                    instrument = spot.toBuilder().setBase("NOPE").build()
                  })
            })
        .isEqualTo(Refusal(Status.Code.NOT_FOUND, ErrorCodes.NOT_FOUND))
    runBlocking {
      val market =
          gateway.hosts.getMarket(
              getMarketRequest {
                hostId = "exchange"
                instrument = spot
              })
      assertThat(market.market).isEqualTo(FakeExecutionHost.SPOT_MARKET.toContract())
    }
  }

  // The errors.

  @Test
  fun `each error of a host arrives as its status, with the error in it`() {
    val codes =
        ErrorCodes::class
            .java
            .declaredFields
            .filter { it.type == String::class.java }
            .map { it.get(null) as String }
    assertThat(codes.size).isEqualTo(21)
    for (code in codes + "ADDED_LATER") {
      val error =
          ExecutionError(
              code,
              "Why",
              nativeCode = "10001",
              nativeDescription = "the host's words",
              issues = listOf(ExecutionError.Issue("order.limit.price", "off the tick")),
          )
      exchange.onCall = { throw ExecutionHostException(error) }

      for (call in calls(gateway.account(live)).filterKeys { it != "a stream" }.values) {
        val failure = failureOf(call)!!
        assertThat(failure.status.code, name = code).isEqualTo(grpcStatusOf(code))
        assertThat(failure.errorDetail(), name = code).isEqualTo(error)
      }
    }
    assertThat(gateway.logged).isEmpty()
  }

  @Test
  fun `what nobody expected is an internal error that says nothing of what was thrown`() {
    exchange.onCall = { credential ->
      throw IllegalStateException(
          "The pool at db.internal:5432 refused ${credential.secrets.first()}",
          RuntimeException("because of $PASSPHRASE"))
    }
    exchange.orders = { error("The feed of ${it.secrets.first()} broke") }

    for ((what, call) in calls(gateway.account(live))) {
      val failure = failureOf(call)!!
      assertThat(Refusal(failure.status.code, failure.errorDetail()?.code), name = what)
          .isEqualTo(Refusal(Status.Code.INTERNAL, ErrorCodes.UNEXPECTED_ERROR))
      for (inside in listOf(SECRET, PASSPHRASE, "db.internal", "IllegalStateException", "feed")) {
        assertThat(said(failure), name = what).doesNotContain(inside)
      }
      assertThat(failure.errorDetail()!!.issues).isEmpty()
    }
    // The log says where the failure happened and its type, but nothing from its message.
    assertThat(gateway.logged.size).isEqualTo(3)
    for (line in gateway.logged) {
      assertThat(line).contains("IllegalStateException")
      for (inside in listOf(SECRET, PASSPHRASE, "db.internal", "live-key")) {
        assertThat(line).doesNotContain(inside)
      }
    }
  }

  @Test
  fun `a secret a host puts in its error does not leave the gateway`() {
    exchange.onCall = { credential ->
      credential as Credential.ApiKey
      throw ExecutionHostException(
          ExecutionError(
              ErrorCodes.CREDENTIAL_REJECTED,
              "No account for ${credential.secret}",
              nativeCode = "401",
              nativeDescription = "bad sign for ${credential.secret}/${credential.passphrase}",
              issues = listOf(ExecutionError.Issue(null, "passphrase ${credential.passphrase}")),
          ))
    }
    exchange.orders = { credential ->
      flow {
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.CREDENTIAL_REJECTED, "No stream for ${credential.secrets.first()}"))
      }
    }

    for ((what, call) in calls(gateway.account(live))) {
      val failure = failureOf(call)!!
      assertThat(Refusal(failure.status.code, failure.errorDetail()?.code), name = what)
          .isEqualTo(Refusal(Status.Code.UNAUTHENTICATED, ErrorCodes.CREDENTIAL_REJECTED))
      assertThat(said(failure), name = what).doesNotContain(SECRET)
      assertThat(said(failure), name = what).doesNotContain(PASSPHRASE)
    }
    assertThat(gateway.logged).isEmpty()
  }

  @Test
  fun `an answer that breaks the contract's rules is passed on as the host gave it`() {
    // A host's answers are checked by its tests and its conformance run, not by the gateway.
    exchange.wallets =
        listOf(Wallet(asset = "", total = BigDecimal.ONE, available = BigDecimal.ONE))
    val unnamed =
        Order(
            id = "",
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
            side = io.plurex.sdk.execution.OrderSide.BUY,
            instrument = Instrument.Spot("BTC", "USDT"),
            state = OrderState.LIVE,
            sizeTraded = BigDecimal.ZERO,
            type = Order.Limit(BigDecimal.ONE, BigDecimal.TEN))
    exchange.orders = { flowOf(OrderStreamMessage.Reset(listOf(unnamed))) }

    val wallets = runBlocking { gateway.account(live).listWallets(listWalletsRequest {}) }
    val reset = runBlocking {
      gateway.account(live).subscribeToOrders(subscribeToOrdersRequest {}).first()
    }

    assertThat(wallets.itemsList.map { it.asset }).containsExactly("")
    assertThat(reset.reset.ordersList.map { it.id }).containsExactly("")
    assertThat(gateway.logged).isEmpty()
  }

  // The streams.

  private fun followed(orders: Flow<OrderStreamMessage>): Pair<Int, StatusException?> {
    exchange.orders = { orders }
    var received = 0
    val failure = failureOf {
      gateway.account(live).subscribeToOrders(subscribeToOrdersRequest {}).collect { received++ }
    }
    return received to failure
  }

  @Test
  fun `a stream that fails ends with the status of what it failed with`() {
    val (received, failure) =
        followed(
            flow {
              emit(OrderStreamMessage.Reset(emptyList()))
              throw ExecutionHostException(
                  ExecutionError(ErrorCodes.RATE_LIMITED, "No more", nativeCode = "429"))
            })

    assertThat(received).isEqualTo(1)
    assertThat(failure!!.status.code).isEqualTo(Status.Code.RESOURCE_EXHAUSTED)
    assertThat(failure.errorDetail())
        .isEqualTo(ExecutionError(ErrorCodes.RATE_LIMITED, "No more", nativeCode = "429"))
  }

  @Test
  fun `a stream that stops with no error ends with one`() {
    val (received, failure) = followed(flow { emit(OrderStreamMessage.Reset(emptyList())) })

    assertThat(received).isEqualTo(1)
    assertThat(Refusal(failure!!.status.code, failure.errorDetail()?.code))
        .isEqualTo(Refusal(Status.Code.UNAVAILABLE, ErrorCodes.UNAVAILABLE))
  }

  @Test
  fun `a stream the host does not have is refused as not supported`() {
    val minimal = FakeExecutionHost(capabilities = FakeExecutionHost.MINIMAL)
    InProcessGateway(minimal).use { gateway ->
      val account = gateway.account(minimal.account)
      assertThat(refusalOf { account.subscribeToOrders(subscribeToOrdersRequest {}).first() })
          .isEqualTo(Refusal(Status.Code.UNIMPLEMENTED, ErrorCodes.NOT_SUPPORTED))
      assertThat(
              refusalOf {
                account.subscribeToTransactions(subscribeToTransactionsRequest {}).first()
              })
          .isEqualTo(Refusal(Status.Code.UNIMPLEMENTED, ErrorCodes.NOT_SUPPORTED))
    }
  }

  @Test
  fun `when a client stops following a stream, the host's stream is stopped`() {
    val following = CompletableDeferred<Unit>()
    val stopped = CompletableDeferred<Unit>()
    exchange.orders = {
      flow {
        try {
          emit(OrderStreamMessage.Reset(emptyList()))
          following.complete(Unit)
          awaitCancellation()
        } finally {
          stopped.complete(Unit)
        }
      }
    }

    runBlocking {
      // Taking only the first message cancels the call.
      gateway.account(live).subscribeToOrders(subscribeToOrdersRequest {}).first()

      withTimeout(5_000) {
        following.await()
        stopped.await()
      }
    }
    assertThat(gateway.logged).isEmpty()
  }

  // Health.

  @Test
  fun `health reports serving once the gateway says it is, and not after it stops`() {
    val health = HealthGrpc.newBlockingStub(gateway.channel)
    fun statusOf(service: String) =
        health.check(HealthCheckRequest.newBuilder().setService(service).build()).status
    val named = Gateway.SERVICES.filter { it.isNotEmpty() }
    assertThat(named)
        .containsExactly(
            "plurex.execution.hosts.v1.HostService",
            "plurex.execution.hosts.v1.AccountService",
            "plurex.paper.v1.PaperAccountService",
            "plurex.execution.venues.v1.VenueService")
    for (service in named) {
      val unknown = runCatching { statusOf(service) }.exceptionOrNull() as StatusRuntimeException
      assertThat(unknown.status.code).isEqualTo(Status.Code.NOT_FOUND)
    }

    gateway.gateway.serving()
    for (service in Gateway.SERVICES) {
      assertThat(statusOf(service), name = service).isEqualTo(ServingStatus.SERVING)
    }

    gateway.gateway.stopping()
    for (service in Gateway.SERVICES) {
      assertThat(statusOf(service), name = service).isEqualTo(ServingStatus.NOT_SERVING)
    }
    assertThat(refusalOf { gateway.hosts.listHosts(listHostsRequest {}) }).isNull()
  }
}
