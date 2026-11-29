package io.plurex.sdk.provider.bybit

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import io.plurex.sdk.conformance.CheckContext
import io.plurex.sdk.conformance.CheckResult
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformanceConfig
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.listEvery
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.provider.bybit.client.*
import io.plurex.sdk.provider.bybit.host.markets.BybitMarkets
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class BybitExecutionHostTest {
  private val account = Credential.ApiKey(BYBIT_ID, "key", "secret")
  private val btcSpot = Instrument.Spot("BTC", "USDT")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val btcUsdcPerp = Instrument.Perp("BTC", "USDC")
  private val btcPerpInv = Instrument.PerpInv("BTC", "USD")

  /** A small Bybit: four markets, a cross margined account, a hedged long in the USDT perp. */
  private val client =
      FakeBybitV5Client().apply {
        val perp =
            BybitInstrument(
                symbol = "BTCUSDT",
                baseCoin = "BTC",
                quoteCoin = "USDT",
                settleCoin = "USDT",
                status = BybitV5InstrumentStatus.Trading,
                contractType = BybitContractType.LinearPerpetual,
                lotSizeFilter =
                    BybitSizeFilter(
                        qtyStep = BigDecimal("0.001"),
                        minOrderQty = BigDecimal("0.001"),
                        minNotionalValue = BigDecimal("5")),
                priceFilter = BybitPriceFilter(tickSize = BigDecimal("0.1")),
                leverageFilter =
                    BybitV5LeverageFilter(
                        minLeverage = BigDecimal("1"),
                        maxLeverage = BigDecimal("100"),
                        leverageStep = BigDecimal("0.01")))
        instruments =
            mapOf(
                BybitProductType.spot to
                    listOf(
                        BybitInstrument(
                            symbol = "BTCUSDT",
                            baseCoin = "BTC",
                            quoteCoin = "USDT",
                            status = BybitV5InstrumentStatus.Trading,
                            lotSizeFilter =
                                BybitSizeFilter(
                                    basePrecision = BigDecimal("0.000001"),
                                    quotePrecision = BigDecimal("0.0000001"),
                                    minOrderQty = BigDecimal("0.000011"),
                                    minOrderAmt = BigDecimal("5")),
                            priceFilter = BybitPriceFilter(BigDecimal("0.1")))),
                BybitProductType.linear to
                    listOf(
                        perp,
                        perp.copy(symbol = "BTCPERP", quoteCoin = "USDC", settleCoin = "USDC")),
                BybitProductType.inverse to
                    listOf(
                        perp.copy(
                            symbol = "BTCUSD",
                            quoteCoin = "USD",
                            settleCoin = "BTC",
                            contractType = BybitContractType.InversePerpetual)))
        symbols =
            mapOf(
                BybitProductType.linear to mapOf("BTCUSDT" to btcPerp, "BTCPERP" to btcUsdcPerp),
                BybitProductType.inverse to mapOf("BTCUSD" to btcPerpInv))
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
  fun `the host says what it is and declares nothing it does not do yet`() {
    val host = testObj.host
    val not = CursorQueryCapability.NOT_SUPPORTED

    assertThat(host.id).isEqualTo(BYBIT_ID)
    assertThat(host.kind).isEqualTo(HostKind.Exchange)
    assertThat(host.supportedCredentialTypes).containsExactly(CredentialType.API_KEY)
    assertThat(host.supportedInstrumentTypes)
        .containsExactly(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)
    // Every instrument type the host lists is one the conversion to Bybit takes.
    host.supportedInstrumentTypes.forEach { it.toBybitProductType() }

    val capabilities = host.capabilities
    assertThat(
            listOf(
                    capabilities.getOrder.supportsByClientOrderId,
                    capabilities.getOrder.supportsByClientOrderIdForInstrument,
                    capabilities.getOrders.supportsByIds,
                    capabilities.getOrders.supportsByClientOrderIds,
                    capabilities.getOrders.supportsByClientOrderIdsForInstrument,
                    capabilities.submitOrder.supportsClientOrderId,
                    capabilities.cancelOrder.supportsByClientOrderId,
                    capabilities.cancelOrder.supportsByClientOrderIdForInstrument,
                    capabilities.cancelOrders.supportsByIds,
                    capabilities.cancelOrders.supportsByClientOrderIds,
                    capabilities.cancelOrders.supportsByClientOrderIdsForInstrument,
                    capabilities.cancelAllOrders.supportsGlobal,
                    capabilities.cancelAllOrders.supportsByInstrument,
                    capabilities.supportsGetMarketLeverage,
                    capabilities.supportsSetMarketLeverage,
                    capabilities.supportsGetMarketPositionMode,
                    capabilities.supportsSetMarketPositionMode,
                    capabilities.supportsSubscribeToOrders,
                    capabilities.supportsSubscribeToTransactions,
                )
                .distinct())
        .containsExactly(false)
    assertThat(
            listOf(
                    capabilities.listOpenOrders.global,
                    capabilities.listOpenOrders.byInstrument,
                    capabilities.listClosedOrders.global,
                    capabilities.listClosedOrders.byInstrument,
                    capabilities.listClosedOrders.globalBefore,
                    capabilities.listClosedOrders.byInstrumentBefore,
                    capabilities.listClosedOrders.globalAfter,
                    capabilities.listClosedOrders.byInstrumentAfter,
                    capabilities.listFills.byOrderId,
                    capabilities.listFills.global,
                    capabilities.listFills.byInstrument,
                    capabilities.listTransactions,
                )
                .distinct())
        .containsExactly(not)
    assertThat(capabilities.supportedTransactionTypes).isEmpty()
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
    val byId = OrderIdentifier.ById("1")
    val order =
        NewOrder(
            instrument = btcSpot,
            side = OrderSide.BUY,
            reduceOnly = false,
            type =
                NewOrder.Limit(
                    size = BigDecimal.ONE,
                    price = BigDecimal("60000"),
                    timeInForce = LimitOrderTif.GTC,
                    postOnly = false))
    val calls =
        listOf<suspend () -> Any?>(
            { testObj.getOrder(account, byId) },
            { testObj.getOrders(account, OrderIdentifiers.ByIds(listOf("1"))) },
            { testObj.listOpenOrders(account) },
            { testObj.listClosedOrders(account, ClosedOrdersQuery(OrdersScope.Global)) },
            { testObj.listFills(account, FillsQuery.Global) },
            { testObj.listTransactions(account) },
            { testObj.getMarketLeverage(account, btcPerp) },
            { testObj.getMarketPositionMode(account, btcPerp) },
            { testObj.submitOrder(account, order) },
            { testObj.cancelOrder(account, byId) },
            { testObj.cancelOrders(account, OrderIdentifiers.ByIds(listOf("1"))) },
            { testObj.cancelAllOrders(account) },
            { testObj.setMarketLeverage(account, btcPerp, BigDecimal.TEN) },
            { testObj.setMarketPositionMode(account, btcPerp, PositionMode.HEDGING) },
            { testObj.subscribeToOrders(account) },
            { testObj.subscribeToTransactions(account) },
        )

    for (call in calls) assertThat(codeOf(call)).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `the host passes the conformance suite's description and portfolio checks`() {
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
              config = ConformanceConfig(markets = markets),
              markets = markets,
          )
      val checks =
          Conformance.checks(markets).filter {
            it.scope == CheckScope.DESCRIPTION || it.scope == CheckScope.PORTFOLIO
          }
      assertThat(checks).isNotEmpty()

      for (check in checks) {
        assertThat(check.run(context), name = check.name).isInstanceOf(CheckResult.Passed::class)
      }
      // Six checks that take no market, and the account's state in each of the three markets.
      assertThat(checks.size).isEqualTo(9)
    }
  }
}
