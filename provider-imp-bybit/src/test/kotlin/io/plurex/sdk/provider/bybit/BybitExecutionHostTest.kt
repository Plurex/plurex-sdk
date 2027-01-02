package io.plurex.sdk.provider.bybit

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import io.plurex.sdk.conformance.CheckResult
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.ConformanceReport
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
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketPositionModeSpec
import io.plurex.sdk.execution.MarketSettingEffectScope
import io.plurex.sdk.execution.MarketSettingSpecs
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
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.provider.bybit.client.*
import io.plurex.sdk.provider.bybit.client.BybitEnv
import java.math.BigDecimal
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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

  /**
   * A small Bybit: four markets, and a cross margin account with a hedged long in the USDT
   * perpetual.
   */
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

  /** One market on each page, so that a listing must be read to its end. */
  private val testObj = BybitExecutionHost(client, warmMarkets(client, pageSize = 1))

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @Test
  fun `the host says what it is, and declares everything but a transaction stream`() {
    val host = testObj.host
    val newestFirst = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)

    assertThat(host.id).isEqualTo(BYBIT_ID)
    assertThat(host.providerId).isEqualTo(BYBIT_ID)
    // Its markets trade on the exchange's own venue.
    assertThat(host.venueIds).containsExactly(BYBIT_ID)
    assertThat(host.kind).isEqualTo(HostKind.Exchange)
    assertThat(host.supportedCredentialTypes).containsExactly(CredentialType.API_KEY)
    assertThat(host.supportedInstrumentTypes)
        .containsExactly(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)
    // Every instrument type that the host lists can be converted to a Bybit product type.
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
                listTransactions = newestFirst,
                submitOrder = SubmitOrderCapabilities(supportsClientOrderId = true),
                cancelOrder = CancelOrderCapabilities(true, true),
                cancelOrders = CancelOrdersCapabilities(true, true, true),
                cancelAllOrders = CancelAllOrdersCapabilities(true, true),
                supportsGetMarketLeverage = true,
                supportsSetMarketLeverage = true,
                supportsGetMarketPositionMode = true,
                supportsSetMarketPositionMode = true,
                supportsSubscribeToOrders = true,
                supportsSubscribeToTransactions = false,
                supportedTransactionTypes = TransactionType.entries,
                supportedWalletGroups = emptyList(),
            ))
  }

  @Test
  fun `a market has a setting exactly where the host can serve it`() {
    val markets = runBlocking { testObj.listEvery { testObj.listMarkets(cursor = it) } }
    val specs = markets.associate { it.instrument to it.settingSpecs }
    val market = MarketSettingEffectScope.MARKET

    // Spot has neither setting. The leverage of every contract can be read and set.
    assertThat(specs.getValue(btcSpot)).isEqualTo(MarketSettingSpecs())
    for (contract in listOf(btcPerp, btcUsdcPerp, btcPerpInv)) {
      val leverage = specs.getValue(contract).leverage!!
      assertThat(leverage.supportsGet to leverage.setEffectScope).isEqualTo(true to market)
      assertThat(specs.getValue(contract).positionMode!!.supportsGet).isEqualTo(true)
    }
    // Only USDT perpetuals can hold both sides, so only their position mode can be set.
    assertThat(specs.getValue(btcPerp).positionMode)
        .isEqualTo(
            MarketPositionModeSpec(
                listOf(PositionMode.NETTING, PositionMode.HEDGING), true, market))
    for (oneWay in listOf(btcUsdcPerp, btcPerpInv)) {
      assertThat(specs.getValue(oneWay).positionMode)
          .isEqualTo(MarketPositionModeSpec(listOf(PositionMode.NETTING), true, null))
    }
  }

  private fun pointedAt(env: String?) =
      ProviderSettings(BYBIT_ID) { name -> env.takeIf { name == "PLUREX_PROVIDER_BYBIT_ENV" } }

  @Test
  fun `the setting env picks the Bybit the provider reaches, and production is the default`() {
    assertThat(BybitEnv.from(pointedAt(null))).isEqualTo(BybitEnv.Prod)
    assertThat(BybitEnv.from(pointedAt("prod"))).isEqualTo(BybitEnv.Prod)
    assertThat(BybitEnv.from(pointedAt("test"))).isEqualTo(BybitEnv.Testnet)
    assertThat(BybitEnv.from(pointedAt("demo"))).isEqualTo(BybitEnv.Demo)
    assertThat(BybitEnv.Testnet.restBaseHost).isEqualTo("api-testnet.bybit.com")
    assertThat(BybitEnv.Demo.restBaseHost).isEqualTo("api-demo.bybit.com")
    assertThat(BybitEnv.Demo.streamBaseHost).isEqualTo("stream-demo.bybit.com")
    BybitProvider(pointedAt("demo")).use { provider ->
      assertThat(provider.target).isEqualTo(ProviderTarget(BYBIT_ID, ProviderEnvironment.DEMO))
    }
    BybitProvider(pointedAt(null)).use { provider ->
      assertThat(provider.target.toString()).isEqualTo("environment prod")
    }
  }

  @Test
  fun `a value that names no environment stops the provider, saying what there is`() {
    val refused = runCatching { BybitProvider(pointedAt("testnet")) }.exceptionOrNull()

    assertThat(refused?.message)
        .isEqualTo("PLUREX_PROVIDER_BYBIT_ENV is 'testnet': it must be one of prod, test, demo")
  }

  @Test
  fun `the provider offers the one host at once, which loads its markets when it is asked to`() {
    client.calls.clear()
    val provider = BybitProvider(client, FakeBybitMarketData())
    assertThat(client.calls).isEmpty()

    val hosts = runBlocking { provider.hosts() }

    assertThat(hosts.map { it.host.id }).containsExactly(BYBIT_ID)
    assertThat(hosts.single()).isInstanceOf(BybitExecutionHost::class)
    assertThat(client.calls).isEmpty()
    runBlocking { hosts.single().refreshMarkets(Duration.INFINITE) }
    val loaded = client.calls.toList()
    assertThat(loaded).containsExactly("getInstruments", "getInstruments", "getInstruments")
    assertThat(runBlocking { hosts.single().getMarket(btcPerp) }.instrument).isEqualTo(btcPerp)
    assertThat(client.calls).isEqualTo(loaded)
    provider.close()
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
    // The markets are cached, so reading them sends nothing to Bybit.
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `the portfolio is read as the SDK's types, each listing as one page`() {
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
    for (credential in listOf(Credential.ApiKey("another-exchange", "key", "secret"))) {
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
              { testObj.listTransactions(credential) },
              { testObj.getMarketLeverage(credential, btcPerp) },
              { testObj.getMarketPositionMode(credential, btcPerp) },
              { testObj.setMarketLeverage(credential, btcPerp, BigDecimal.TEN) },
              { testObj.setMarketPositionMode(credential, btcPerp, PositionMode.HEDGING) },
              { testObj.subscribeToOrders(credential) },
              { testObj.subscribeToTransactions(credential) },
          )
      for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    }
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `a listing that is one page takes no cursor, and refuses one before Bybit is called`() {
    val calls =
        listOf<suspend () -> Any?>(
            { testObj.listWallets(account, cursor = "a cursor") },
            { testObj.listOpenPositions(account, "a cursor") },
            { testObj.listMarginStates(account, "a cursor") },
            { testObj.listOpenOrders(account, OrdersScope.Global, "a cursor") },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `a kind of instrument the host has no markets of is not supported, and as a market is not found`() {
    val future = Instrument.Future("BTC", "USDT", java.time.LocalDate.of(2026, 12, 25))
    val calls =
        listOf<suspend () -> Any?>(
            { testObj.getMarketState(account, future) },
            { testObj.submitOrder(account, order.copy(instrument = future)) },
            { testObj.listOpenOrders(account, OrdersScope.ByInstrument(future)) },
            { testObj.listFills(account, FillsQuery.ByInstrument(future)) },
            { testObj.cancelAllOrders(account, OrdersScope.ByInstrument(future)) },
            { testObj.getMarketLeverage(account, future) },
            { testObj.getMarketPositionMode(account, future) },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { testObj.getMarket(future) }).isEqualTo(ErrorCodes.NOT_FOUND)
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
  fun `the transaction stream, which Bybit has no feed for, is refused as not supported`() {
    assertThat(codeOf { testObj.subscribeToTransactions(account) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `settings, transactions and the order stream are served through the host`() {
    client.transactionLog =
        listOf(
            BybitV5TransactionLogEntry(
                id = "deposit-1",
                transactionTime = System.currentTimeMillis().toString(),
                type = "DEPOSIT",
                currency = "USDT",
                change = BigDecimal("25")))
    client.accountFeed = { flowOf(NativeFeedSignal.Live) }
    runBlocking {
      assertThat(testObj.getMarketLeverage(account, btcPerp))
          .isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("10")))
      assertThat(testObj.getMarketPositionMode(account, btcPerp)).isEqualTo(PositionMode.HEDGING)
      assertThat(testObj.setMarketLeverage(account, btcPerp, BigDecimal("5")))
          .isEqualTo(MarketLeverageSetting.Enabled(BigDecimal("5")))
      assertThat(testObj.setMarketPositionMode(account, btcPerp, PositionMode.NETTING))
          .isEqualTo(PositionMode.NETTING)

      val transaction = testObj.listTransactions(account).items.single()
      assertThat(transaction.id).isEqualTo("deposit-1")
      assertThat(transaction.type).isEqualTo(TransactionType.DEPOSIT)

      val resting = testObj.submitOrder(account, order)
      assertThat(testObj.subscribeToOrders(account).first())
          .isEqualTo(OrderStreamMessage.Reset(listOf(testObj.getOrder(account, byIdOf(resting)))))
    }
  }

  private fun byIdOf(order: Order) = OrderIdentifier.ById(order.id)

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

  private val book = FakeBook(bid = BigDecimal("60000"), ask = BigDecimal("60001"))

  /** One run of the suite: its report, the account it ran on, and what the account held before. */
  private class Assessed(
      val report: ConformanceReport,
      val account: FakeBybitAccount,
      val coinsBefore: Map<String, BigDecimal>,
      val equityBefore: BigDecimal,
  )

  /**
   * Runs the whole suite against the host, with a fake Bybit that trades at [book]. The account
   * holds USDT and USDC, and BTC that it bought on spot a month ago. That order is old enough to
   * test reading back through the histories, and it was charged a fee.
   */
  private fun assess(allowOrdersToTrade: Boolean): Assessed {
    client.accountKey = account.key
    client.accountFeed = client::pushingFeed
    val traded = client.trading(book, mapOf("USDT" to "100", "USDC" to "25"))
    return runBlocking {
      val aMonthAgo = System.currentTimeMillis() - 30.days.inWholeMilliseconds
      client.now = { aMonthAgo }
      client.placeOrder(
          account,
          BybitV5NewOrder(
              category = BybitProductType.spot,
              symbol = "BTCUSDT",
              side = BybitSideV5.Buy,
              orderType = BybitV5OrderType.Market,
              marketUnit = BybitV5MarketUnit.baseCoin,
              qty = BigDecimal("0.001"),
              timeInForce = BybitV5TimeInForce.IOC))
      client.now = System::currentTimeMillis
      client.calls.clear()
      client.placed.clear()
      val coinsBefore = traded.coins.toMap()
      val equityBefore = traded.wallet(emptyList()).totalEquity!!

      val markets = testObj.listEvery { testObj.listMarkets(cursor = it) }
      assertThat(markets.map { it.instrument })
          .containsExactly(btcSpot, btcUsdcPerp, btcPerp, btcPerpInv)
      val report =
          Conformance.assess(
              // Checks every answer and stream message against the contract's rules as well.
              host = ContractCheckingExecutionHost(testObj),
              credential = account,
              topOfBook = { TopOfBook(book.bid, book.ask) },
              config =
                  ConformanceConfig(
                      markets = markets,
                      allowOrdersToTrade = allowOrdersToTrade,
                      badCredential = Credential.ApiKey(BYBIT_ID, "nobody", "nothing"),
                      missingOrderId = "BTC-USDT-SPOT::999999",
                      patience = 300.milliseconds,
                      streamPatience = 300.milliseconds,
                  ),
          )

      assertThat(report.failed.map { it.check.name }, name = report.format()).isEmpty()
      assertThat(report.fixtures.filter { it.failed }, name = report.format()).isEmpty()
      assertThat(report.conforms, name = report.format()).isEqualTo(allowOrdersToTrade)
      assertThat(report.records.map { it.check.scope }.toSet())
          .isEqualTo(CheckScope.entries.toSet())
      // Every check of the suite ran, and none was left out.
      assertThat(report.records.map { it.check.name })
          .isEqualTo(Conformance.checks(markets).map { it.name })
      // No order is still working, no position is held, and every setting has its original value.
      assertThat(client.working()).isEmpty()
      assertThat(traded.flat()).isEqualTo(true)
      assertThat(traded.settings())
          .isEqualTo(
              listOf("BTCPERP", "BTCUSDT", "BTCUSD").associateWith { BigDecimal.TEN to false })
      Assessed(report, traded, coinsBefore, equityBefore)
    }
  }

  /** The checks that a report skipped, each with its reason. */
  private fun ConformanceReport.skips(): Map<String, String> =
      skipped.associate { it.check.name to (it.result as CheckResult.Skipped).reason }

  private val spot = "Spot(base=BTC, quote=USDT)"
  private val usdcPerp = "Perp(base=BTC, quote=USDC)"
  private val usdtPerp = "Perp(base=BTC, quote=USDT)"
  private val inverse = "PerpInv(base=BTC, quote=USD)"
  private val contracts = listOf(usdcPerp, usdtPerp, inverse)

  /**
   * The checks that the suite skips for Bybit whether or not orders may trade, each with its
   * reason. They need something that Bybit, or one of these markets, does not have:
   * - Spot has no leverage and no position mode.
   * - Only the USDT perpetual can hold both sides of a position, and it offers both modes.
   * - The minimum size of each contract is its size increment.
   * - Every market takes every option of a limit order, so there is none to refuse.
   * - The inverse contract has no minimum value.
   * - Bybit has no feed of an account's transactions.
   */
  private val alwaysSkipped: Map<String, String> =
      mapOf(
          "The leverage of $spot is read and set" to
              "Neither the host nor $spot declares that its leverage can be read",
          "A leverage $spot does not accept is refused" to
              "Neither the host nor $spot declares that its leverage can be set",
          "The position mode of $spot is read and set" to
              "Neither the host nor $spot declares that its position mode can be read",
          "A position mode $usdtPerp does not offer is refused" to
              "$usdtPerp offers every position mode, so there is none to refuse",
          "A value below the minimum value is refused in $inverse" to
              "$inverse does not publish a minimum value",
          "The transaction stream opens" to NO_TRANSACTION_STREAM,
          "The transaction stream reported the postings of the run" to NO_TRANSACTION_STREAM,
      ) +
          listOf(spot, usdcPerp, inverse).flatMap {
            listOf(
                "A position mode $it does not offer is refused" to
                    "Neither the host nor $it declares that its position mode can be set",
                "A limit order to open a long and one to open a short both rest in a hedged $it" to
                    "$it does not declare a position effect on limit orders")
          } +
          (contracts + spot).map {
            "An order option $it does not declare is refused" to
                "$it declares every option of a limit order, so there is none to refuse"
          } +
          contracts.map {
            "A size below the minimum size is refused in $it" to
                "The minimum size of $it is its size increment, so no size is below it"
          }

  @Test
  fun `the host passes the conformance suite with every order resting, and leaves the account as it was`() {
    val assessed = assess(allowOrdersToTrade = false)
    val report = assessed.report

    // On top of the checks that are always skipped, the ten checks of each market that let an
    // order trade.
    assertThat(report.skips(), name = report.format())
        .isEqualTo(
            alwaysSkipped +
                listOf(spot, usdcPerp, usdtPerp, inverse).flatMap {
                  listOf(
                      "A market order trades and is traded back in $it" to TRADING_OFF,
                      "A limit order priced to trade fills in $it" to TRADING_OFF,
                      "A fill or kill order trades its whole size in $it" to TRADING_OFF,
                      "A market order $it does not declare is refused" to TRADING_OFF,
                      "A post only order that would trade is refused in $it" to TRADING_OFF,
                      "A hedged $it holds a long and a short at once" to TRADING_OFF,
                      "A trigger market order rests and is cancelled in $it" to TRADING_OFF,
                      "A trigger market order fires and trades in $it" to TRADING_OFF,
                      "A trigger limit order fires and trades in $it" to TRADING_OFF,
                      "The fills of the orders that traded in $it are listed" to TRADING_OFF)
                })
    assertThat(report.skipped.size to report.records.count { it.passed }).isEqualTo(60 to 94)
    // No order of the run traded. Each was cancelled, and the account holds what it held before.
    val placed = client.orders.drop(1)
    assertThat(placed.filter { it.orderStatus != BybitV5OrderStatus.Cancelled }).isEmpty()
    assertThat(placed.isNotEmpty()).isEqualTo(true)
    assertThat(assessed.account.coins.toMap()).isEqualTo(assessed.coinsBefore)
  }

  @Test
  fun `the host passes the conformance suite with orders that trade, and leaves the account flat`() {
    val assessed = assess(allowOrdersToTrade = true)
    val report = assessed.report

    // On top of the checks that are always skipped, the hedged position check in markets that
    // cannot hold both sides.
    assertThat(report.skips(), name = report.format())
        .isEqualTo(
            alwaysSkipped +
                mapOf(
                    "A hedged $spot holds a long and a short at once" to "$spot has no positions",
                    "A hedged $usdcPerp holds a long and a short at once" to
                        "$usdcPerp does not declare a position effect on an order that trades",
                    "A hedged $inverse holds a long and a short at once" to
                        "$inverse does not declare a position effect on an order that trades"))
    assertThat(report.skipped.size to report.records.count { it.passed }).isEqualTo(23 to 131)
    // Orders traded in every market, and each was traded back. The account holds what it held
    // before, less the fees and the spread. No coin balance is higher, and the total value is less
    // than a dollar lower.
    val filled = client.orders.drop(1).filter { it.orderStatus == BybitV5OrderStatus.Filled }
    assertThat(filled.map { it.category to it.symbol }.toSet())
        .isEqualTo(
            setOf(
                BybitProductType.spot to "BTCUSDT",
                BybitProductType.linear to "BTCPERP",
                BybitProductType.linear to "BTCUSDT",
                BybitProductType.inverse to "BTCUSD"))
    val coins = assessed.account.coins
    for ((coin, before) in assessed.coinsBefore) assertThat(coins.getValue(coin) <= before, coin)
        .isEqualTo(true)
    val lost = assessed.equityBefore - assessed.account.wallet(emptyList()).totalEquity!!
    assertThat(lost > BigDecimal.ZERO && lost < BigDecimal.ONE, "lost $lost").isEqualTo(true)
  }

  private companion object {
    const val TRADING_OFF =
        "The run is not allowed to let an order trade (config.allowOrdersToTrade is off)"
    const val NO_TRANSACTION_STREAM =
        "The host does not declare a transaction stream (supportsSubscribeToTransactions)"
  }
}
