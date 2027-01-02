package io.plurex.sdk.provider.valr

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualByComparingTo
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.conformance.CheckResult
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.ConformanceReport
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.listEvery
import io.plurex.sdk.execution.AssetValue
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
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.ProviderTarget
import io.plurex.sdk.execution.SubmitOrderCapabilities
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.provider.valr.client.ValrAccount
import io.plurex.sdk.provider.valr.client.ValrAccountLeverageInformation
import io.plurex.sdk.provider.valr.client.ValrCurrencyPairTypes
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import io.plurex.sdk.provider.valr.client.ValrSetLeverageRequest
import io.plurex.sdk.provider.valr.client.ValrStatusTypes
import io.plurex.sdk.provider.valr.client.ValrTransactionRecord
import io.plurex.sdk.provider.valr.client.ValrTransactionTypeInfo
import io.plurex.sdk.provider.valr.client.valrError
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.flow.flow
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

  /**
   * A small VALR: three markets, and an account with balances, margin and a long in the perpetual.
   */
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

  /**
   * One market on each page, so that a listing must be read to its end. The host is created on
   * first use, with the markets that the test has set by then.
   */
  private val testObj by lazy { ValrExecutionHost(client, warmMarkets(client, pageSize = 1)) }

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  /** The calls made to VALR since the markets were loaded. */
  private fun accountCalls() = client.calls

  @Test
  fun `the host says what it is, and declares what it does and nothing it does not`() {
    val host = testObj.host
    val not = CursorQueryCapability.NOT_SUPPORTED
    val newestFirst = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

    assertThat(host.id).isEqualTo(VALR_ID)
    assertThat(host.providerId).isEqualTo(VALR_ID)
    // Its markets trade on the exchange's own venue.
    assertThat(host.venueIds).containsExactly(VALR_ID)
    assertThat(host.kind).isEqualTo(HostKind.Exchange)
    assertThat(host.supportedCredentialTypes).containsExactly(CredentialType.API_KEY)
    assertThat(host.supportedInstrumentTypes)
        .containsExactly(InstrumentType.SPOT, InstrumentType.PERP)
    // Every instrument type that the host lists can be converted to a VALR symbol.
    assertThat(listOf(btcZar, btcPerp).map { it.toValrSymbol() })
        .containsExactly("BTCZAR", "BTCUSDTPERP")

    assertThat(host.capabilities)
        .isEqualTo(
            HostCapabilities(
                // VALR finds an order by client order ID only within a pair.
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
                supportsSubscribeToOrders = true,
                supportsSubscribeToTransactions = true,
                supportedWalletGroups = emptyList(),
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

  private fun pointedAt(env: String?) =
      ProviderSettings(VALR_ID) { name -> env.takeIf { name == "PLUREX_PROVIDER_VALR_ENV" } }

  @Test
  fun `VALR has production alone, and any other environment stops the provider`() {
    ValrProvider(pointedAt(null)).use { provider ->
      assertThat(provider.target).isEqualTo(ProviderTarget(VALR_ID, ProviderEnvironment.PROD))
    }
    ValrProvider(pointedAt("prod")).close()
    for (other in listOf("test", "demo")) {
      val refused = runCatching { ValrProvider(pointedAt(other)) }.exceptionOrNull()
      assertThat(refused?.message)
          .isEqualTo(
              "PLUREX_PROVIDER_VALR_ENV is '$other': VALR has no $other environment. It has prod")
    }
    assertThat(runCatching { ValrProvider(pointedAt("live")) }.exceptionOrNull()?.message)
        .isEqualTo("PLUREX_PROVIDER_VALR_ENV is 'live': it must be one of prod, test, demo")
  }

  @Test
  fun `the provider offers the one host at once, which loads its markets when it is asked to`() {
    val provider = ValrProvider(client, FakeValrMarketData())
    assertThat(client.calls).isEmpty()

    val hosts = runBlocking { provider.hosts() }

    assertThat(hosts.map { it.host.id }).containsExactly(VALR_ID)
    assertThat(hosts.single()).isInstanceOf(ValrExecutionHost::class)
    assertThat(client.calls).isEmpty()
    runBlocking { hosts.single().refreshMarkets(Duration.INFINITE) }
    val loaded = client.calls.toList()
    assertThat(loaded).containsExactly("currencyPairs", "orderTypes")
    assertThat(runBlocking { hosts.single().listMarkets() }.items.isEmpty()).isFalse()
    assertThat(client.calls).isEqualTo(loaded)
    provider.close()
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
    // The markets are cached, so reading them sends nothing to VALR.
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `no market says it has a position mode, as the host has none to read or set`() {
    val all = runBlocking { testObj.listEvery { testObj.listMarkets(cursor = it) } }

    assertThat(all.map { it.settingSpecs.positionMode }.distinct()).containsExactly(null)
    assertThat(all.map { it.settingSpecs.leverage != null }).containsExactly(false, false, true)
  }

  @Test
  fun `the portfolio is read as the SDK's types, each listing as one page`() {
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
    for (credential in listOf(Credential.ApiKey("another-exchange", "key", "secret"))) {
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
              { testObj.getMarketPositionMode(credential, btcPerp) },
              { testObj.setMarketPositionMode(credential, btcPerp, PositionMode.NETTING) },
              { testObj.submitOrder(credential, order) },
              { testObj.cancelOrder(credential, byId) },
              { testObj.cancelOrders(credential, OrderIdentifiers.ByIds(listOf(byId.orderId))) },
              { testObj.cancelAllOrders(credential) },
              { testObj.subscribeToOrders(credential) },
              { testObj.subscribeToTransactions(credential) },
          )
      for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    }
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `the streams are checked when they are asked for, and VALR is called when they are collected`() {
    val orders = testObj.subscribeToOrders(account)
    val transactions = testObj.subscribeToTransactions(account)
    assertThat(client.calls).isEmpty()

    client.accountFeed = { flow { emit(NativeFeedSignal.Live) } }
    val followed = collected(orders)
    val posted = collected(transactions)

    // VALR's feed ended, and the end of a stream is always an error.
    assertThat(followed)
        .isEqualTo(listOf(OrderStreamMessage.Reset(emptyList())) to ErrorCodes.UNAVAILABLE)
    assertThat(posted).isEqualTo(listOf(TransactionStreamMessage.Opened) to ErrorCodes.UNAVAILABLE)
    // Each stream opens a separate socket.
    assertThat(client.calls.count { it == "subscribeToAccount" }).isEqualTo(2)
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
            { testObj.getOrder(account, OrderIdentifier.ByClientOrderId("mine")) },
            { testObj.getOrders(account, OrderIdentifiers.ByClientOrderIds(listOf("mine"))) },
            { testObj.listFills(account, FillsQuery.ByOrderId(byId.orderId)) },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `a listing VALR answers whole gave out no cursor, and refuses any`() {
    val calls =
        listOf<suspend () -> Any?>(
            { testObj.listWallets(account, cursor = "1") },
            { testObj.listOpenPositions(account, "1") },
            { testObj.listMarginStates(account, "1") },
            { testObj.listOpenOrders(account, OrdersScope.Global, "1") },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(accountCalls()).isEmpty()
  }

  @Test
  fun `a cursor of one listing is no cursor of another, and VALR is not called with it`() {
    client.transactions =
        List(100) {
          ValrTransactionRecord(
              id = "tx-$it",
              transactionType = ValrTransactionTypeInfo("FUTURES_FUNDING_EARNED"),
              creditCurrency = "USDT",
              creditValue = BigDecimal("4.25"),
              eventAt = "2025-01-01T16:00:00.000Z")
        }
    val ofTransactions = runBlocking { testObj.listTransactions(account) }.nextCursor!!
    client.calls.clear()

    assertThat(codeOf { testObj.listFills(account, FillsQuery.Global, ofTransactions) })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { testObj.listClosedOrders(account, cursor = ofTransactions) })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { testObj.listTransactions(account, "tx-99") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(accountCalls()).isEmpty()
    // The listing that issued the cursor accepts it, and asks VALR for the records after those
    // already read.
    assertThat(runBlocking { testObj.listTransactions(account, ofTransactions) }.items).isEmpty()
    assertThat(client.transactionStarts.last())
        .isEqualTo(Instant.parse("2025-01-01T16:00:00Z") to 100)
  }

  @Test
  fun `an order in a kind of market VALR has none of is not supported, and in a market it does not list not found`() {
    val inverse = order.copy(instrument = Instrument.PerpInv("BTC", "USD"))
    val unlisted = order.copy(instrument = Instrument.Spot("SOL", "USDT"))

    assertThat(codeOf { testObj.submitOrder(account, inverse) }).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.submitOrder(account, unlisted) }).isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(client.limits).isEmpty()
    assertThat(accountCalls()).isEmpty()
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

  /**
   * The top of each market's book. The suite prices its orders from it, and the fake fills at it.
   */
  private val tops =
      mapOf(
          "BTCUSDT" to TopOfBook(BigDecimal("60000"), BigDecimal("60001")),
          "BTCZAR" to TopOfBook(BigDecimal("1100000"), BigDecimal("1100050")),
          "BTCUSDTPERP" to TopOfBook(BigDecimal("60010"), BigDecimal("60012")),
          "ETHUSDTPERP" to TopOfBook(BigDecimal("3000"), BigDecimal("3000.5")))

  private val startingFunds =
      mapOf("BTC" to "0.5", "ZAR" to "50", "USDT" to "1000", "USDC" to "250")

  /**
   * Runs the whole suite, with no check left out, against a fake VALR that funds, matches and
   * reports orders. It has two spot markets and two perpetuals. The account can buy in one spot
   * market, and can only sell in the other. Its history covers more than one page, and goes back to
   * an order that is older than eight days and was charged a fee.
   */
  private fun assess(
      allowOrdersToTrade: Boolean,
      refusesInResponse: Boolean,
  ): Pair<ConformanceReport, FakeValrExchange> {
    client.accountKey = account.key
    client.pairs +=
        valrPairFixture(
            "ETHUSDTPERP",
            "ETH",
            "USDT",
            type = ValrCurrencyPairTypes.FUTURE,
            minBaseAmount = "0.01",
            minQuoteAmount = "5",
            tickSize = "0.5",
            baseDecimalPlaces = 3,
            initialMarginFraction = 0.05)
    val exchange =
        FakeValrExchange(
            client,
            book = tops::getValue,
            funds = startingFunds,
            refusesInResponse = refusesInResponse)
    val now = Clock.System.now()
    repeat(120) { exchange.filledBefore("recent-$it", "BTCUSDT", now - 1.hours - it.minutes) }
    exchange.filledBefore("aged", "BTCUSDT", now - 10.days)

    return runBlocking {
      val markets = testObj.listEvery { testObj.listMarkets(cursor = it) }
      // Every market that the fake lists: two of each kind that VALR has.
      assertThat(markets.map { it.instrument })
          .containsExactly(btcUsdt, btcZar, btcPerp, Instrument.Perp("ETH", "USDT"))
      val report =
          Conformance.assess(
              // Checks every answer and stream message against the contract's rules as well.
              host = ContractCheckingExecutionHost(testObj),
              credential = account,
              topOfBook = { tops.getValue(it.toValrSymbol()) },
              config =
                  ConformanceConfig(
                      markets = markets,
                      allowOrdersToTrade = allowOrdersToTrade,
                      badCredential = Credential.ApiKey(VALR_ID, "nobody", "nothing"),
                      // An ID in this host's format: a market's name, then an ID in VALR's format.
                      missingOrderId = "BTC-USDT-SPOT::00000000-0000-4000-8000-000000000000",
                      patience = 300.milliseconds,
                      streamPatience = 300.milliseconds,
                  ))

      assertThat(report.failed.map { it.check.name }, name = report.format()).isEmpty()
      assertThat(report.fixtures.map { it.failed }, name = report.format())
          .containsExactly(false, false)
      assertThat(report.conforms, name = report.format()).isEqualTo(allowOrdersToTrade)
      // No check was left out, and every scope has one.
      assertThat(report.records.map { it.check.name })
          .isEqualTo(Conformance.checks(markets).map { it.name })
      assertThat(report.records.map { it.check.scope }.toSet())
          .isEqualTo(CheckScope.entries.toSet())
      report to exchange
    }
  }

  @Test
  fun `orders that trade are read as VALR reports them, with their fills, postings and position`() {
    FakeValrExchange(client, book = tops::getValue, funds = startingFunds)
    fun submit(instrument: Instrument, side: OrderSide, type: NewOrder.Type) = runBlocking {
      testObj.submitOrder(account, NewOrder(instrument, side, reduceOnly = false, type = type))
    }

    // A spot buy by quote amount buys what the amount pays for at the ask, rounded down to the size
    // increment.
    val notional = MarketSizing.Notional(BigDecimal("12"))
    val bought = submit(btcUsdt, OrderSide.BUY, NewOrder.Market(notional, MarketOrderTif.IOC))
    assertThat(bought.state).isEqualTo(OrderState.FILLED)
    assertThat(bought.type).isEqualTo(Order.Market(notional))
    assertThat(bought.sizeTraded).isEqualByComparingTo(BigDecimal("0.00019999"))
    assertThat(bought.averagePrice).isNotNull().isEqualByComparingTo(BigDecimal("60001"))
    assertThat(bought.totalFees).containsExactly(AssetValue("BTC", BigDecimal("0.00000019999")))
    runBlocking {
      assertThat(testObj.getOrder(account, OrderIdentifier.ById(bought.id)))
          .isEqualTo(bought.copy(origin = null))
      val legs = testObj.listTransactions(account).items
      assertThat(legs.map { it.type })
          .containsExactly(
              TransactionType.TRADE, TransactionType.TRADE, TransactionType.TRADING_FEE)
      assertThat(legs.map { it.amount })
          .containsExactly(
              AssetValue("USDT", BigDecimal("-11.99959999")),
              AssetValue("BTC", BigDecimal("0.00019999")),
              AssetValue("BTC", BigDecimal("-0.00000019999")))
      assertThat(legs.map { it.orderId }.distinct()).containsExactly(bought.id)
    }

    // This good till cancelled limit order is priced through the book, so it fills at the ask and
    // opens a long. A larger sell then closes the long and leaves a short, which is a different
    // position.
    val limit = NewOrder.Limit(BigDecimal("0.001"), BigDecimal("60100"), LimitOrderTif.GTC, false)
    val opened = submit(btcPerp, OrderSide.BUY, limit)
    assertThat(opened.state).isEqualTo(OrderState.FILLED)
    assertThat(opened.averagePrice).isNotNull().isEqualByComparingTo(BigDecimal("60012"))
    val long = runBlocking { testObj.listOpenPositions(account).items.single() }
    assertThat(long.longSide?.size).isEqualTo(BigDecimal("0.001"))
    assertThat(long.longSide?.entryPrice).isEqualTo(BigDecimal("60012"))

    val size = MarketSizing.Size(BigDecimal("0.003"))
    val sold = submit(btcPerp, OrderSide.SELL, NewOrder.Market(size, MarketOrderTif.IOC))
    runBlocking {
      val position = (testObj.getMarketState(account, btcPerp) as MarketState.Derivative).position
      assertThat(position.longSide).isNull()
      assertThat(position.shortSide?.size).isEqualTo(BigDecimal("0.002"))
      assertThat(position.shortSide?.entryPrice).isEqualTo(BigDecimal("60010"))
      assertThat(position.shortSide?.id == long.longSide?.id).isEqualTo(false)

      val fills = testObj.listFills(account, FillsQuery.ByInstrument(btcPerp)).items
      assertThat(fills.map { it.orderId }).containsExactly(sold.id, opened.id)
      assertThat(fills.map { it.side }).containsExactly(OrderSide.SELL, OrderSide.BUY)
      // The fee of each fill, and between them the loss from closing the long two dollars lower.
      // VALR names no market, order or position for these records.
      val postings = testObj.listTransactions(account).items.filter { it.orderId == null }
      assertThat(postings.map { it.type })
          .containsExactly(
              TransactionType.TRADING_FEE, TransactionType.SETTLEMENT, TransactionType.TRADING_FEE)
      assertThat(postings[1].amount).isEqualTo(AssetValue("USDT", BigDecimal("-0.002")))
      assertThat(postings.map { it.instrument }.distinct()).containsExactly(null)
      assertThat(postings.map { it.positionId }.distinct()).containsExactly(null)
    }
  }

  private fun ConformanceReport.skippedWithReasons(): Map<String, String> =
      skipped.associate { it.check.name to (it.result as CheckResult.Skipped).reason }

  /**
   * The checks that the suite skips whether or not orders may trade, because VALR or a market lacks
   * what they need.
   */
  private val skippedForWhatValrHasNot: Map<String, String> = buildMap {
    val spots = listOf(btcUsdt, btcZar)
    val perps = listOf(btcPerp, Instrument.Perp("ETH", "USDT"))
    for (market in spots) {
      put(
          "The leverage of $market is read and set",
          "Neither the host nor $market declares that its leverage can be read")
      put(
          "A leverage $market does not accept is refused",
          "Neither the host nor $market declares that its leverage can be set")
    }
    for (market in spots + perps) {
      put(
          "The position mode of $market is read and set",
          "Neither the host nor $market declares that its position mode can be read")
      put(
          "A position mode $market does not offer is refused",
          "Neither the host nor $market declares that its position mode can be set")
      put(
          "A limit order to open a long and one to open a short both rest in a hedged $market",
          "$market does not declare a position effect on limit orders")
    }
    for (market in perps) {
      put(
          "A trigger limit order rests and is cancelled in $market",
          "$market does not declare trigger limit orders")
    }
    put(
        "A size below the minimum size is refused in $btcPerp",
        "The minimum size of $btcPerp is its size increment, so no size is below it")
  }

  @Test
  fun `the host passes the conformance suite, and leaves no order working`() {
    // VALR accepts each failing order, and the order then reads as failed.
    val (report, exchange) = assess(allowOrdersToTrade = false, refusesInResponse = false)

    val tradingOff =
        "The run is not allowed to let an order trade (config.allowOrdersToTrade is off)"
    assertThat(report.skippedWithReasons(), name = report.format())
        .isEqualTo(
            skippedForWhatValrHasNot +
                report.markets
                    .map { it.instrument }
                    .flatMap { market ->
                      listOf(
                          "A market order trades and is traded back in $market",
                          "A limit order priced to trade fills in $market",
                          "A fill or kill order trades its whole size in $market",
                          "A market order $market does not declare is refused",
                          "A post only order that would trade is refused in $market",
                          "A hedged $market holds a long and a short at once",
                          "A trigger market order rests and is cancelled in $market",
                          "A trigger market order fires and trades in $market",
                          "A trigger limit order fires and trades in $market",
                          "The fills of the orders that traded in $market are listed")
                    }
                    .associateWith { tradingOff })
    // No order is still working, nothing traded, and the account is unchanged.
    assertThat(client.working()).isEmpty()
    assertThat(client.orders.count { it.status == ValrStatusTypes.FILLED }).isEqualTo(121)
    assertThat(client.trades.size).isEqualTo(121)
    assertThat(exchange.heldPositions()).isEmpty()
    assertThat(exchange.funds()).isEqualTo(startingFunds.mapValues { BigDecimal(it.value) })
    assertThat(report.markets.map { exchange.leverageOf(it.symbol) }.distinct()).containsExactly(5)
  }

  @Test
  fun `the host passes the conformance suite with orders that trade, and leaves the account flat`() {
    // VALR refuses each failing order in its answer to the request.
    val (report, exchange) = assess(allowOrdersToTrade = true, refusesInResponse = true)

    assertThat(report.skippedWithReasons(), name = report.format())
        .isEqualTo(
            skippedForWhatValrHasNot +
                listOf(btcUsdt, btcZar).associate {
                  "A hedged $it holds a long and a short at once" to "$it has no positions"
                } +
                listOf(btcPerp, Instrument.Perp("ETH", "USDT")).associate {
                  "A hedged $it holds a long and a short at once" to
                      "$it does not declare a position effect on an order that trades"
                } +
                (listOf(btcUsdt, btcZar) + listOf(btcPerp, Instrument.Perp("ETH", "USDT")))
                    .flatMap {
                      val why = "$it does not declare trigger market orders"
                      listOf(
                          "A trigger market order rests and is cancelled in $it" to why,
                          "A trigger market order fires and trades in $it" to why)
                    } +
                listOf(btcPerp, Instrument.Perp("ETH", "USDT")).associate {
                  "A trigger limit order fires and trades in $it" to
                      "$it does not declare trigger limit orders"
                })
    // No order is still working, no position is held, and the leverage has its original value.
    assertThat(client.working()).isEmpty()
    assertThat(exchange.heldPositions()).isEmpty()
    assertThat(client.balances().map { it.reserved.signum() }.distinct()).containsExactly(0)
    assertThat(report.markets.map { exchange.leverageOf(it.symbol) }.distinct()).containsExactly(5)

    // In each market, two market orders and two limit orders traded. On spot, a trigger order
    // traded too.
    // Each was then traded back.
    val traded = client.trades.filterNot { it.orderId == "aged" || it.orderId.startsWith("recent") }
    assertThat(traded.groupingBy { it.currencyPair }.eachCount())
        .isEqualTo(tops.keys.associateWith { if (it.endsWith("PERP")) 8 else 10 })
    // Everything bought was sold again. The account holds what it started with, less the fees and
    // the spread of the trades. USDC was never traded.
    val funds = exchange.funds()
    val started = startingFunds.mapValues { BigDecimal(it.value) }
    val btcFees = traded.filter { it.feeCurrency == "BTC" }.sumOf { it.fee }
    assertThat(funds.getValue("BTC").compareTo(started.getValue("BTC") - btcFees)).isEqualTo(0)
    assertThat(btcFees.signum()).isEqualTo(1)
    assertThat(funds.getValue("USDC")).isEqualTo(started.getValue("USDC"))
    for ((currency, most) in mapOf("ZAR" to "1", "USDT" to "1")) {
      val lost = started.getValue(currency) - funds.getValue(currency)
      assertThat(lost.signum(), name = "$currency lost $lost").isEqualTo(1)
      assertThat(lost < BigDecimal(most), name = "$currency lost $lost").isEqualTo(true)
    }
  }
}
