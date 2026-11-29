package io.plurex.sdk.provider.bybit

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import io.plurex.sdk.conformance.CheckContext
import io.plurex.sdk.conformance.CheckResult
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.listEvery
import io.plurex.sdk.execution.CancelAllOrdersCapabilities
import io.plurex.sdk.execution.CancelOrderCapabilities
import io.plurex.sdk.execution.CancelOrdersCapabilities
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.GetOrderCapabilities
import io.plurex.sdk.execution.GetOrdersCapabilities
import io.plurex.sdk.execution.HostCapabilities
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.ListClosedOrdersCapabilities
import io.plurex.sdk.execution.ListFillsCapabilities
import io.plurex.sdk.execution.ListOpenOrdersCapabilities
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.SubmitOrderCapabilities
import io.plurex.sdk.provider.bybit.client.*
import io.plurex.sdk.provider.bybit.host.markets.BybitMarkets
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class BybitExecutionHostTest {
  private val account = Credential.ApiKey(BYBIT_ID, "key", "secret")
  private val btcSpot = Instrument.Spot("BTC", "USDT")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val btcUsdcPerp = Instrument.Perp("BTC", "USDC")
  private val btcPerpInv = Instrument.PerpInv("BTC", "USD")
  private val byId = OrderIdentifier.ById("BTC-USDT-SPOT::999")
  private val limit =
      NewOrder.Limit(
          size = BigDecimal("0.001"),
          price = BigDecimal("60000"),
          timeInForce = LimitOrderTif.GTC,
          postOnly = false)
  private val order =
      NewOrder(instrument = btcSpot, side = OrderSide.BUY, reduceOnly = false, type = limit)

  /** A small Bybit: four markets, a cross margined account, a hedged long in the USDT perp. */
  private val client =
      FakeBybitV5Client().apply {
        withMarkets()
        accountInfo = { accountInfoFixture("REGULAR_MARGIN") }
        walletBalances = {
          listOf(unifiedWalletFixture(totalInitialMargin = "12.5", totalMaintenanceMargin = "1.25"))
        }
        val long =
            bybitV5PositionFixture()
                .copy(
                    positionIdx = 1,
                    symbol = "BTCUSDT",
                    side = BybitSideV5.Buy,
                    size = BigDecimal("0.002"),
                    avgPrice = BigDecimal("60000"),
                    markPrice = BigDecimal("61000"),
                    liqPrice = BigDecimal("37688"),
                    unrealisedPnl = BigDecimal("2"),
                    leverage = BigDecimal("10"))
        val flatShort =
            long.copy(positionIdx = 2, side = null, size = BigDecimal.ZERO, liqPrice = null)
        positions = { category, symbol, settleCoin ->
          val usdtPerp =
              category == BybitProductType.linear &&
                  (symbol == "BTCUSDT" || (symbol == null && settleCoin == "USDT"))
          if (usdtPerp) listOf(long, flatShort) else emptyList()
        }
      }

  /** One market a page, so that the listing has to be followed to its end. */
  private val testObj =
      BybitExecutionHost(client, MarketCatalogue(pageSize = 1, load = BybitMarkets(client)::load))

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @Test
  fun `the host says what it is, and declares its orders and fills and nothing it does not do yet`() {
    val host = testObj.host
    val not = CursorQueryCapability.NOT_SUPPORTED
    val newestFirst = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

    assertThat(host.id).isEqualTo(BYBIT_ID)
    assertThat(host.kind).isEqualTo(HostKind.Exchange)
    assertThat(host.supportedCredentialTypes).containsExactly(CredentialType.API_KEY)
    assertThat(host.supportedInstrumentTypes)
        .containsExactly(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)
    // Every instrument type the host lists is one the conversion to Bybit takes.
    host.supportedInstrumentTypes.forEach { it.toBybitProductType() }

    assertThat(host.capabilities)
        .isEqualTo(
            HostCapabilities(
                getOrder = GetOrderCapabilities(true, true),
                getOrders = GetOrdersCapabilities(true, true, true),
                listOpenOrders = ListOpenOrdersCapabilities(newestFirst, newestFirst),
                listClosedOrders =
                    ListClosedOrdersCapabilities(
                        newestFirst,
                        newestFirst,
                        newestFirst,
                        newestFirst,
                        newestFirst,
                        newestFirst),
                listFills = ListFillsCapabilities(newestFirst, newestFirst, newestFirst),
                listTransactions = not,
                submitOrder = SubmitOrderCapabilities(supportsClientOrderId = true),
                cancelOrder = CancelOrderCapabilities(true, true),
                cancelOrders = CancelOrdersCapabilities(true, true, true),
                cancelAllOrders = CancelAllOrdersCapabilities(true, true),
                supportsGetMarketLeverage = false,
                supportsSetMarketLeverage = false,
                supportsGetMarketPositionMode = false,
                supportsSetMarketPositionMode = false,
                supportsSubscribeToOrders = false,
                supportsSubscribeToTransactions = false,
                supportedTransactionTypes = emptyList(),
            ))
  }

  @Test
  fun `the provider offers the one host`() {
    val hosts = runBlocking { BybitProvider(client).hosts() }

    assertThat(hosts.map { it.host.id }).containsExactly(BYBIT_ID)
    assertThat(hosts.single()).isInstanceOf(BybitExecutionHost::class)
  }

  @Test
  fun `markets are listed in pages, searched, and read by instrument`() {
    val all = runBlocking { testObj.listEvery { testObj.listMarkets(cursor = it) } }

    assertThat(all.map { it.instrument }).containsExactly(btcSpot, btcUsdcPerp, btcPerp, btcPerpInv)
    assertThat(all.map { it.symbol }).containsExactly("BTCUSDT", "BTCPERP", "BTCUSDT", "BTCUSD")
    assertThat(runBlocking { testObj.listMarkets(MarketsQuery(search = "usdt perp")).items })
        .containsExactly(all[2])
    assertThat(runBlocking { testObj.getMarket(btcPerpInv) }).isEqualTo(all[3])
    assertThat(codeOf { testObj.getMarket(Instrument.Spot("SOL", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(codeOf { testObj.listMarkets(cursor = "not a cursor") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    // The markets are held: Bybit is asked once for each of its three categories.
    assertThat(client.calls).containsExactly("getInstruments", "getInstruments", "getInstruments")
  }

  @Test
  fun `the portfolio is read in the kit's shapes, each listing as one page`() {
    runBlocking {
      val wallets = testObj.listWallets(account)
      assertThat(wallets.nextCursor).isNull()
      assertThat(wallets.items.map { it.asset }).containsExactly("BTC", "USDT")
      assertThat(wallets.items.map { it.total })
          .containsExactly(BigDecimal("0.00011992"), BigDecimal("61.08001472"))

      val positions = testObj.listOpenPositions(account)
      assertThat(positions.nextCursor).isNull()
      val position = positions.items.single()
      assertThat(position.instrument).isEqualTo(btcPerp)
      assertThat(position.longSide!!.size).isEqualTo(BigDecimal("0.002"))
      assertThat(position.shortSide).isNull()
      assertThat(position.mode).isEqualTo(PositionMode.HEDGING)

      val margin = testObj.listMarginStates(account)
      assertThat(margin.nextCursor).isNull()
      assertThat(margin.items.single().initialMargin).isEqualTo(BigDecimal("12.5"))

      val derivative = testObj.getMarketState(account, btcPerp) as MarketState.Derivative
      assertThat(derivative.position).isEqualTo(position)
      assertThat(derivative.leverageSetting)
          .isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("10")))

      val spot = testObj.getMarketState(account, btcSpot) as MarketState.Spot
      assertThat(spot.base.available).isEqualTo(BigDecimal("0.00011992"))
      assertThat(spot.quote.available).isEqualTo(BigDecimal("61.08001472"))
    }
  }

  @Test
  fun `a credential that is not this host's API key is refused before Bybit is called`() {
    val refused =
        listOf(
            Credential.ApiKey("another-exchange", "key", "secret"),
            Credential.PaperApiKey(BYBIT_ID, "plxp_key", "secret"),
        )
    for (credential in refused) {
      val calls =
          listOf<suspend () -> Any?>(
              { testObj.listWallets(credential) },
              { testObj.listOpenPositions(credential) },
              { testObj.listMarginStates(credential) },
              { testObj.getMarketState(credential, btcPerp) },
              { testObj.getMarketState(credential, btcSpot) },
              { testObj.getOrder(credential, byId) },
              { testObj.getOrders(credential, OrderIdentifiers.ByIds(listOf(byId.orderId))) },
              { testObj.listOpenOrders(credential) },
              { testObj.listClosedOrders(credential) },
              { testObj.listFills(credential) },
              { testObj.submitOrder(credential, order) },
              { testObj.cancelOrder(credential, byId) },
              { testObj.cancelOrders(credential, OrderIdentifiers.ByIds(listOf(byId.orderId))) },
              { testObj.cancelAllOrders(credential) },
          )
      for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    }
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `a failure of Bybit's client comes through as it was thrown`() {
    val thrown = bybitError(ErrorCodes.RATE_LIMITED, "Slow down", retCode = 10006)
    client.walletBalances = { throw thrown }

    val caught = runCatching { runBlocking { testObj.listWallets(account) } }.exceptionOrNull()

    assertThat(caught).isEqualTo(thrown)
  }

  @Test
  fun `every call that is not implemented yet is refused as not supported`() {
    val calls =
        listOf<suspend () -> Any?>(
            { testObj.listTransactions(account) },
            { testObj.getMarketLeverage(account, btcPerp) },
            { testObj.getMarketPositionMode(account, btcPerp) },
            { testObj.setMarketLeverage(account, btcPerp, BigDecimal.TEN) },
            { testObj.setMarketPositionMode(account, btcPerp, PositionMode.HEDGING) },
            { testObj.subscribeToOrders(account) },
            { testObj.subscribeToTransactions(account) },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `an order is submitted, read, listed and cancelled through the host`() {
    runBlocking {
      val accepted = testObj.submitOrder(account, order.copy(clientOrderId = "mine"))

      assertThat(accepted.id).isEqualTo("BTC-USDT-SPOT::1")
      assertThat(accepted.state).isEqualTo(OrderState.PENDING)
      val read = testObj.getOrder(account, OrderIdentifier.ByClientOrderId("mine"))
      assertThat(read.id).isEqualTo(accepted.id)
      assertThat(read.state).isEqualTo(OrderState.LIVE)
      assertThat(testObj.getOrders(account, OrderIdentifiers.ByIds(listOf(accepted.id, "1"))))
          .containsExactly(read)
      assertThat(testObj.listOpenOrders(account).items).containsExactly(read)
      assertThat(testObj.listOpenOrders(account, OrdersScope.ByInstrument(btcPerp)).items).isEmpty()

      assertThat(testObj.cancelOrders(account, OrderIdentifiers.ByIds(listOf(accepted.id))))
          .containsExactly(CancelResult.Accepted(accepted.id))
      testObj.cancelAllOrders(account)

      assertThat(testObj.listOpenOrders(account).items).isEmpty()
      val closed = testObj.listClosedOrders(account).items.single()
      assertThat(closed.id).isEqualTo(accepted.id)
      assertThat(closed.state).isEqualTo(OrderState.CANCELLED)
      assertThat(testObj.listFills(account, FillsQuery.ByOrderId(accepted.id)).items).isEmpty()
    }
    assertThat(codeOf { testObj.cancelOrder(account, OrderIdentifier.ById("BTC-USDT-SPOT::1")) })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(codeOf { testObj.getOrder(account, byId) }).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `an order off its market's rules is refused before Bybit is called`() {
    val offIncrement = order.copy(type = limit.copy(size = BigDecimal("0.0010005")))

    assertThat(codeOf { testObj.submitOrder(account, offIncrement) })
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(client.placed).isEmpty()
  }

  @Test
  fun `the host passes the conformance suite, and leaves no order working`() {
    client.accountKey = account.key
    runBlocking {
      val markets =
          testObj
              .listEvery { testObj.listMarkets(cursor = it) }
              .groupBy { it.instrument.type }
              .values
              .map { it.first() }
      assertThat(markets.map { it.instrument.type })
          .containsExactly(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)
      val context =
          CheckContext(
              host = testObj,
              credential = account,
              topOfBook = { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) },
              config =
                  ConformanceConfig(
                      markets = markets,
                      badCredential = Credential.ApiKey(BYBIT_ID, "nobody", "nothing"),
                      missingOrderId = "BTC-USDT-SPOT::999",
                      patience = 300.milliseconds,
                  ),
              markets = markets,
          )
      val checks = Conformance.checks(markets)

      for (check in checks) {
        assertThat(check.run(context), name = check.name).isInstanceOf(CheckResult.Passed::class)
        check.rollback(context)
      }
      assertThat(checks.map { it.scope }.toSet()).isEqualTo(CheckScope.entries.toSet())
      // Six checks that take no market, three in each of the three markets, and the last two.
      assertThat(checks.size).isEqualTo(17)
      // An order rested and was cancelled in each market, and no other was ever accepted.
      assertThat(client.orders.map { it.orderStatus })
          .containsExactly(
              BybitV5OrderStatus.Cancelled,
              BybitV5OrderStatus.Cancelled,
              BybitV5OrderStatus.Cancelled)
    }
  }
}
