package io.plurex.sdk.provider.valr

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
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.provider.valr.client.ValrAccount
import io.plurex.sdk.provider.valr.client.ValrAccountLeverageInformation
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import io.plurex.sdk.provider.valr.client.ValrSetLeverageRequest
import io.plurex.sdk.provider.valr.client.ValrStatusTypes
import io.plurex.sdk.provider.valr.client.ValrTransactionRecord
import io.plurex.sdk.provider.valr.client.ValrTransactionTypeInfo
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.host.markets.ValrMarkets
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrExecutionHostTest {
  private val account = Credential.ApiKey(VALR_ID, "key", "secret")
  private val btcZar = Instrument.Spot("BTC", "ZAR")
  private val btcUsdt = Instrument.Spot("BTC", "USDT")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val byId = OrderIdentifier.ById("BTC-ZAR-SPOT::999")
  private val limit =
      NewOrder.Limit(
          size = BigDecimal("0.001"),
          price = BigDecimal("1000000"),
          timeInForce = LimitOrderTif.GTC,
          postOnly = false)
  private val order =
      NewOrder(instrument = btcZar, side = OrderSide.BUY, reduceOnly = false, type = limit)

  /** A small VALR: three markets, an account with balances, margin and a long in the perpetual. */
  private val client =
      FakeValrClient().apply {
        withMarkets()
        balances = {
          listOf(
              ValrAccount("BTC", BigDecimal("0.5"), BigDecimal("0.1"), BigDecimal("0.6")),
              ValrAccount("ZAR", BigDecimal("250000"), BigDecimal.ZERO, BigDecimal("250000")))
        }
        marginInformation = {
          marginInformationFixture(available = "1000", initialRequired = "12.5")
        }
        leverage = { ValrAccountLeverageInformation(leverageMultiple = 5.0) }
        positions = { listOf(valrPositionFixture(quantity = "0.002")) }
        summaries = listOf(ValrMarketSummary("BTCUSDTPERP", markPrice = BigDecimal("61000")))
      }

  /** One market a page, so that the listing has to be followed to its end. */
  private val testObj =
      ValrExecutionHost(client, MarketCatalogue(pageSize = 1, load = ValrMarkets(client)::load))

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  /** The calls made of VALR's account, which is every call but the markets' load. */
  private fun accountCalls() =
      client.calls.filterNot { it == "currencyPairs" || it == "orderTypes" }

  @Test
  fun `the host says what it is, and declares what it does and nothing it does not`() {
    val host = testObj.host
    val not = CursorQueryCapability.NOT_SUPPORTED
    val newestFirst = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

    assertThat(host.id).isEqualTo(VALR_ID)
    assertThat(host.kind).isEqualTo(HostKind.Exchange)
    assertThat(host.supportedCredentialTypes).containsExactly(CredentialType.API_KEY)
    assertThat(host.supportedInstrumentTypes)
        .containsExactly(InstrumentType.SPOT, InstrumentType.PERP)
    // Every instrument type the host lists is one the conversion to VALR takes.
    assertThat(listOf(btcZar, btcPerp).map { it.toValrSymbol() })
        .containsExactly("BTCZAR", "BTCUSDTPERP")

    assertThat(host.capabilities)
        .isEqualTo(
            HostCapabilities(
                // VALR finds an order by the caller's ID only within a pair.
                getOrder =
                    GetOrderCapabilities(
                        supportsByClientOrderId = false,
                        supportsByClientOrderIdForInstrument = true),
                getOrders =
                    GetOrdersCapabilities(
                        supportsByIds = true,
                        supportsByClientOrderIds = false,
                        supportsByClientOrderIdsForInstrument = true),
                listOpenOrders = ListOpenOrdersCapabilities(newestFirst, newestFirst),
                listClosedOrders =
                    ListClosedOrdersCapabilities(
                        newestFirst,
                        newestFirst,
                        newestFirst,
                        newestFirst,
                        newestFirst,
                        newestFirst),
                // VALR does not list the trades of one order.
                listFills =
                    ListFillsCapabilities(
                        byOrderId = not, global = newestFirst, byInstrument = newestFirst),
                listTransactions = newestFirst,
                submitOrder = SubmitOrderCapabilities(supportsClientOrderId = true),
                cancelOrder = CancelOrderCapabilities(true, true),
                cancelOrders = CancelOrdersCapabilities(true, true, true),
                cancelAllOrders = CancelAllOrdersCapabilities(true, true),
                supportsGetMarketLeverage = true,
                supportsSetMarketLeverage = true,
                supportsGetMarketPositionMode = false,
                supportsSetMarketPositionMode = false,
                supportsSubscribeToOrders = false,
                supportsSubscribeToTransactions = false,
                supportedTransactionTypes =
                    listOf(
                        TransactionType.TRADING_FEE,
                        TransactionType.FUNDING_PAYMENT,
                        TransactionType.BORROW_INTEREST,
                        TransactionType.FINANCING,
                        TransactionType.SETTLEMENT,
                        TransactionType.TRADE,
                        TransactionType.REBATE,
                        TransactionType.DEPOSIT,
                        TransactionType.WITHDRAWAL,
                        TransactionType.TRANSFER,
                        TransactionType.CONVERSION,
                        TransactionType.ADJUSTMENT,
                        TransactionType.OTHER),
            ))
  }

  @Test
  fun `the provider offers the one host`() {
    val hosts = runBlocking { ValrProvider(client).hosts() }

    assertThat(hosts.map { it.host.id }).containsExactly(VALR_ID)
    assertThat(hosts.single()).isInstanceOf(ValrExecutionHost::class)
  }

  @Test
  fun `markets are listed in pages, searched, and read by instrument`() {
    val all = runBlocking { testObj.listEvery { testObj.listMarkets(cursor = it) } }

    assertThat(all.map { it.instrument }).containsExactly(btcUsdt, btcZar, btcPerp)
    assertThat(all.map { it.symbol }).containsExactly("BTCUSDT", "BTCZAR", "BTCUSDTPERP")
    assertThat(runBlocking { testObj.listMarkets(MarketsQuery(search = "usdt perp")).items })
        .containsExactly(all[2])
    assertThat(runBlocking { testObj.getMarket(btcPerp) }).isEqualTo(all[2])
    assertThat(codeOf { testObj.getMarket(Instrument.Spot("SOL", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(codeOf { testObj.listMarkets(cursor = "not a cursor") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    // The markets are held: VALR is asked once for its pairs and once for their order types.
    assertThat(client.calls).containsExactly("currencyPairs", "orderTypes")
  }

  @Test
  fun `no market says it has a position mode, as the host has none to read or set`() {
    val all = runBlocking { testObj.listEvery { testObj.listMarkets(cursor = it) } }

    assertThat(all.map { it.settingSpecs.positionMode }.distinct()).containsExactly(null)
    assertThat(all.map { it.settingSpecs.leverage != null }).containsExactly(false, false, true)
  }

  @Test
  fun `the portfolio is read in the kit's shapes, each listing as one page`() {
    runBlocking {
      val wallets = testObj.listWallets(account)
      assertThat(wallets.nextCursor).isNull()
      assertThat(wallets.items.map { it.asset }).containsExactly("BTC", "ZAR")
      assertThat(wallets.items.map { it.total })
          .containsExactly(BigDecimal("0.6"), BigDecimal("250000"))

      val positions = testObj.listOpenPositions(account)
      assertThat(positions.nextCursor).isNull()
      val position = positions.items.single()
      assertThat(position.instrument).isEqualTo(btcPerp)
      assertThat(position.longSide!!.size).isEqualTo(BigDecimal("0.002"))
      assertThat(position.shortSide).isNull()
      assertThat(position.mode).isEqualTo(PositionMode.NETTING)

      val margin = testObj.listMarginStates(account)
      assertThat(margin.nextCursor).isNull()
      assertThat(margin.items.single().initialMargin).isEqualTo(BigDecimal("12.5"))

      val derivative = testObj.getMarketState(account, btcPerp) as MarketState.Derivative
      assertThat(derivative.position).isEqualTo(position)
      assertThat(derivative.leverageSetting)
          .isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("5.0")))

      val spot = testObj.getMarketState(account, btcZar) as MarketState.Spot
      assertThat(spot.base.available).isEqualTo(BigDecimal("0.5"))
      assertThat(spot.quote.available).isEqualTo(BigDecimal("250000"))
    }
  }

  @Test
  fun `leverage is read and set where the market has it`() {
    runBlocking {
      assertThat(testObj.getMarketLeverage(account, btcPerp))
          .isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("5.0")))
      assertThat(testObj.setMarketLeverage(account, btcPerp, BigDecimal("3")))
          .isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("3")))
    }

    assertThat(client.leverageSets).containsExactly(btcPerp to ValrSetLeverageRequest(3))
    assertThat(codeOf { testObj.setMarketLeverage(account, btcPerp, BigDecimal("11")) })
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(codeOf { testObj.getMarketLeverage(account, btcZar) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.setMarketLeverage(account, btcZar, BigDecimal("3")) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.leverageSets.size).isEqualTo(1)
  }

  @Test
  fun `transactions are listed, with an order's ID as the host gives it`() {
    client.transactions =
        listOf(
            ValrTransactionRecord(
                id = "tx-1",
                transactionType = ValrTransactionTypeInfo("FUTURES_FUNDING_EARNED"),
                creditCurrency = "USDT",
                creditValue = BigDecimal("4.25"),
                eventAt = "2025-01-01T16:00:00.000Z"))

    val page = runBlocking { testObj.listTransactions(account) }

    assertThat(page.nextCursor).isNull()
    assertThat(page.items.map { it.id }).containsExactly("tx-1:credit")
    assertThat(page.items.single().type).isEqualTo(TransactionType.FUNDING_PAYMENT)
    assertThat(page.items.single().type in testObj.host.capabilities.supportedTransactionTypes)
        .isEqualTo(true)
  }

  @Test
  fun `a credential that is not this host's API key is refused before VALR is called`() {
    val refused =
        listOf(
            Credential.ApiKey("another-exchange", "key", "secret"),
            Credential.PaperApiKey(VALR_ID, "plxp_key", "secret"),
        )
    for (credential in refused) {
      val calls =
          listOf<suspend () -> Any?>(
              { testObj.listWallets(credential) },
              { testObj.listOpenPositions(credential) },
              { testObj.listMarginStates(credential) },
              { testObj.getMarketState(credential, btcPerp) },
              { testObj.getMarketState(credential, btcZar) },
              { testObj.getOrder(credential, byId) },
              { testObj.getOrders(credential, OrderIdentifiers.ByIds(listOf(byId.orderId))) },
              { testObj.listOpenOrders(credential) },
              { testObj.listClosedOrders(credential) },
              { testObj.listFills(credential) },
              { testObj.listTransactions(credential) },
              { testObj.getMarketLeverage(credential, btcPerp) },
              { testObj.setMarketLeverage(credential, btcPerp, BigDecimal("2")) },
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
  fun `a failure of VALR's client comes through as it was thrown`() {
    val thrown = valrError(ErrorCodes.RATE_LIMITED, "Slow down")
    client.balances = { throw thrown }

    val caught = runCatching { runBlocking { testObj.listWallets(account) } }.exceptionOrNull()

    assertThat(caught).isEqualTo(thrown)
  }

  @Test
  fun `what the host does not do is refused as not supported, and VALR is not called`() {
    val calls =
        listOf<suspend () -> Any?>(
            { testObj.getMarketPositionMode(account, btcPerp) },
            { testObj.setMarketPositionMode(account, btcPerp, PositionMode.NETTING) },
            { testObj.subscribeToOrders(account) },
            { testObj.subscribeToTransactions(account) },
            { testObj.getOrder(account, OrderIdentifier.ByClientOrderId("mine")) },
            { testObj.getOrders(account, OrderIdentifiers.ByClientOrderIds(listOf("mine"))) },
            { testObj.listFills(account, FillsQuery.ByOrderId(byId.orderId)) },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `an order is submitted, read, listed and cancelled through the host`() {
    runBlocking {
      val accepted = testObj.submitOrder(account, order.copy(clientOrderId = "mine"))

      assertThat(accepted.id).isEqualTo("BTC-ZAR-SPOT::1")
      assertThat(accepted.state).isEqualTo(OrderState.LIVE)
      val read =
          testObj.getOrder(account, OrderIdentifier.ByClientOrderIdForInstrument(btcZar, "mine"))
      assertThat(read.id).isEqualTo(accepted.id)
      assertThat(read.state).isEqualTo(OrderState.LIVE)
      assertThat(testObj.getOrders(account, OrderIdentifiers.ByIds(listOf(accepted.id, "1"))))
          .containsExactly(read)
      assertThat(testObj.listOpenOrders(account).items).containsExactly(read)
      assertThat(testObj.listOpenOrders(account, OrdersScope.ByInstrument(btcPerp)).items).isEmpty()

      assertThat(testObj.cancelOrders(account, OrderIdentifiers.ByClientOrderIds(listOf("mine"))))
          .containsExactly(CancelResult.Accepted("mine"))
      testObj.cancelAllOrders(account)

      assertThat(testObj.listOpenOrders(account).items).isEmpty()
      val closed = testObj.listClosedOrders(account).items.single()
      assertThat(closed.id).isEqualTo(accepted.id)
      assertThat(closed.state).isEqualTo(OrderState.CANCELLED)
      assertThat(testObj.listFills(account).items).isEmpty()
    }
    assertThat(codeOf { testObj.cancelOrder(account, OrderIdentifier.ById("BTC-ZAR-SPOT::1")) })
        .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(codeOf { testObj.getOrder(account, byId) }).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `an order off its market's rules is refused before VALR is called`() {
    val offIncrement = order.copy(type = limit.copy(size = BigDecimal("0.001000005")))

    assertThat(codeOf { testObj.submitOrder(account, offIncrement) })
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(client.limits).isEmpty()
    assertThat(accountCalls()).isEmpty()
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
      // Each kind of market VALR has.
      assertThat(markets.map { it.instrument.type })
          .containsExactly(InstrumentType.SPOT, InstrumentType.PERP)
      val context =
          CheckContext(
              host = testObj,
              credential = account,
              topOfBook = { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) },
              config =
                  ConformanceConfig(
                      markets = markets,
                      badCredential = Credential.ApiKey(VALR_ID, "nobody", "nothing"),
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
      // Six checks that take no market, three in each of the two markets, and the last two.
      assertThat(checks.size).isEqualTo(14)
      // An order rested and was cancelled in each market, and no other was ever accepted.
      assertThat(client.orders.map { it.status })
          .containsExactly(ValrStatusTypes.CANCELLED, ValrStatusTypes.CANCELLED)
      assertThat(client.orders.map { it.pair }).containsExactly("BTCUSDT", "BTCUSDTPERP")
    }
  }
}
