package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class OrderNamingTest {
  private val spot = Instrument.Spot("BTC", "USDT")
  private val perp = Instrument.Perp("BTC", "USDT")

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @Test
  fun `an order ID says its market and the exchange's own ID, and reads back`() {
    val ids =
        mapOf(
            "BTC-USDT-SPOT::1234" to MarketOrderId(spot, "1234"),
            "BTC-USDT-PERP::a-b::c" to MarketOrderId(perp, "a-b::c"),
            "BTC-USD-FUTINV_20261225::7" to
                MarketOrderId(Instrument.FutureInv("BTC", "USD", LocalDate.of(2026, 12, 25)), "7"),
        )
    for ((id, parsed) in ids) {
      assertThat(marketOrderId(id)).isEqualTo(parsed)
      assertThat(parsed.toString()).isEqualTo(id)
    }
  }

  @Test
  fun `what does not read as a market and an ID is the ID of no order`() {
    for (id in listOf("", "1234", "::1234", "BTC-USDT-SPOT::", "BTCUSDT::1", "BTC-USDT::1")) {
      assertThat(marketOrderId(id), name = id).isNull()
    }
  }

  @Test
  fun `an order is closed once it is filled, cancelled or rejected`() {
    assertThat(OrderState.entries.filter { it.isClosed() })
        .containsExactly(OrderState.FILLED, OrderState.CANCELLED, OrderState.REJECTED)
  }

  @Test
  fun `each of several orders is named as one, by the identifier it was given with`() {
    assertThat(OrderIdentifiers.ByIds(listOf("a", "b")).each())
        .containsExactly("a" to OrderIdentifier.ById("a"), "b" to OrderIdentifier.ById("b"))
    assertThat(OrderIdentifiers.ByClientOrderIds(listOf("mine")).each())
        .containsExactly("mine" to OrderIdentifier.ByClientOrderId("mine"))
    assertThat(OrderIdentifiers.ByClientOrderIdsForInstrument(perp, listOf("mine")).each())
        .containsExactly("mine" to OrderIdentifier.ByClientOrderIdForInstrument(perp, "mine"))
  }

  @Test
  fun `a call names a market only where it is given one`() {
    assertThat(OrderIdentifier.ById("a").instrument()).isNull()
    assertThat(OrderIdentifier.ByClientOrderId("a").instrument()).isNull()
    assertThat(OrderIdentifier.ByClientOrderIdForInstrument(perp, "a").instrument()).isEqualTo(perp)
    assertThat(OrderIdentifiers.ByIds(listOf("a")).instrument()).isNull()
    assertThat(OrderIdentifiers.ByClientOrderIds(listOf("a")).instrument()).isNull()
    assertThat(OrderIdentifiers.ByClientOrderIdsForInstrument(spot, listOf("a")).instrument())
        .isEqualTo(spot)
    assertThat(OrdersScope.Global.instrument()).isNull()
    assertThat(OrdersScope.ByInstrument(spot).instrument()).isEqualTo(spot)
    assertThat(FillsQuery.Global.instrument()).isNull()
    assertThat(FillsQuery.ByOrderId("a").instrument()).isNull()
    assertThat(FillsQuery.ByInstrument(perp).instrument()).isEqualTo(perp)
  }

  @Test
  fun `a market the catalogue does not list is not found, and no market is no question`() {
    val catalogue = MarketCatalogue { emptyList() }
    runBlocking { catalogue.refresh(Duration.INFINITE) }

    assertThat(codeOf { catalogue.requireListed(perp) }).isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(codeOf { catalogue.requireListed(null) }).isNull()
  }

  @Test
  fun `the refusals of an order carry their codes`() {
    assertThat(orderNotFound(OrderIdentifier.ById("a").words()).code)
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(orderAlreadyClosed("order a", OrderState.FILLED).code)
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(notACursor().error.code).isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `a cancel is a result, accepted or failed as the cancel failed`() {
    val refusal = orderNotFound("order b")

    val accepted = runBlocking { cancelResult("a") {} }
    val failed = runBlocking { cancelResult("b") { throw ExecutionHostException(refusal) } }

    assertThat(accepted).isEqualTo(CancelResult.Accepted("a"))
    assertThat(failed).isEqualTo(CancelResult.Failed("b", refusal))
  }

  @Test
  fun `a failure that is not the host's refusal is not made a result`() {
    val bug = IllegalStateException("a bug")

    val thrown = runCatching { runBlocking { cancelResult("a") { throw bug } } }.exceptionOrNull()

    assertThat(thrown === bug).isTrue()
  }

  @Test
  fun `results are given for each identifier, as given and in the order given`() {
    val results = listOf(CancelResult.Accepted("b"), CancelResult.Accepted("a"))

    val inOrder = listOf("a", "b", "a", "c").inOrderGiven(results)

    assertThat(inOrder.map { it.identifier }).containsExactly("a", "b", "a", "c")
    assertThat(inOrder.take(3).all { it is CancelResult.Accepted }).isTrue()
    assertThat((inOrder.last() as CancelResult.Failed).error.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `maintenance margin usage is maintenance over equity, held at one`() {
    fun usage(maintenance: String, equity: String) =
        maintenanceMarginUsage(BigDecimal(maintenance), BigDecimal(equity))

    assertThat(usage("0", "100")).isEqualTo(BigDecimal.ZERO)
    assertThat(usage("0", "0")).isEqualTo(BigDecimal.ZERO)
    assertThat(usage("25", "100").compareTo(BigDecimal("0.25"))).isEqualTo(0)
    assertThat(usage("100", "100")).isEqualTo(BigDecimal.ONE)
    assertThat(usage("100", "50")).isEqualTo(BigDecimal.ONE)
    assertThat(usage("100", "-5")).isEqualTo(BigDecimal.ONE)
  }

  @Test
  fun `a host names at least one venue its markets trade on, each by an ID and once`() {
    fun naming(vararg venueIds: String) =
        runCatching {
              Host(
                  "an-exchange",
                  "a-provider",
                  HostKind.Exchange,
                  HostCapabilitiesFixture.none(),
                  emptyList(),
                  CredentialType.entries,
                  venueIds.toList())
            }
            .exceptionOrNull()

    assertThat(naming("an-exchange")).isNull()
    assertThat(naming("an-exchange", "another")).isNull()
    assertThat(naming()).isNotNull().isInstanceOf(IllegalArgumentException::class)
    assertThat(naming("an-exchange", " ")).isNotNull().isInstanceOf(IllegalArgumentException::class)
    assertThat(naming("an-exchange", "an-exchange"))
        .isNotNull()
        .isInstanceOf(IllegalArgumentException::class)
  }

  @Test
  fun `a host takes an API key of its provider, and no other credential`() {
    val capabilities = HostCapabilitiesFixture.none()
    val host =
        Host(
            "an-exchange",
            "a-provider",
            HostKind.Exchange,
            capabilities,
            emptyList(),
            CredentialType.entries,
            listOf("an-exchange"))
    val own = Credential.ApiKey("a-provider", "key", "secret")

    assertThat(host.requireApiKey(own) === own).isTrue()
    assertThat(codeOf { host.requireApiKey(Credential.ApiKey("another", "key", "secret")) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    // A credential names the host's provider, not the host's own ID.
    assertThat(codeOf { host.requireApiKey(Credential.ApiKey("an-exchange", "key", "secret")) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(
            codeOf { host.requireApiKey(Credential.PaperApiKey("a-provider", "plxp_k", "secret")) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(OrderState.LIVE.isClosed()).isFalse()
  }
}

/** A host's capabilities with nothing declared, for a test that does not use them. */
internal object HostCapabilitiesFixture {
  fun none(): HostCapabilities {
    val no = CursorQueryCapability.NOT_SUPPORTED
    return HostCapabilities(
        getOrder = GetOrderCapabilities(false, false),
        getOrders = GetOrdersCapabilities(false, false, false),
        listOpenOrders = ListOpenOrdersCapabilities(no, no),
        listClosedOrders = ListClosedOrdersCapabilities(no, no, no, no, no, no),
        listFills = ListFillsCapabilities(no, no, no),
        listTransactions = no,
        submitOrder = SubmitOrderCapabilities(false),
        cancelOrder = CancelOrderCapabilities(false, false),
        cancelOrders = CancelOrdersCapabilities(false, false, false),
        cancelAllOrders = CancelAllOrdersCapabilities(false, false),
        supportsGetMarketLeverage = false,
        supportsSetMarketLeverage = false,
        supportsGetMarketPositionMode = false,
        supportsSetMarketPositionMode = false,
        supportsSubscribeToOrders = false,
        supportsSubscribeToTransactions = false,
        supportedTransactionTypes = emptyList(),
    )
  }
}
