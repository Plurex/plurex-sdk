package io.plurex.sdk.provider.valr.host.markets

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.conformance.warmedUp
import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderOptionSupport
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.MarketLeverageSpec
import io.plurex.sdk.execution.MarketOrderOptionSupport
import io.plurex.sdk.execution.MarketOrderSizingType
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSettingEffectScope
import io.plurex.sdk.execution.MarketStatus
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.NotionalConstraints
import io.plurex.sdk.execution.PriceConstraints
import io.plurex.sdk.execution.SizeConstraints
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.TriggerReferencePricePolicy
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import io.plurex.sdk.execution.ValueConstraints
import io.plurex.sdk.provider.valr.FakeValrClient
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.client.ValrCurrencyPairTypes
import io.plurex.sdk.provider.valr.client.ValrMarketOrderTypes
import io.plurex.sdk.provider.valr.valrPairFixture
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrMarketsTest {
  private fun bd(value: String) = BigDecimal(value)

  private val ltcBtc =
      valrPairFixture(
          "LTCBTC",
          "LTC",
          "BTC",
          minBaseAmount = "0.0657",
          minQuoteAmount = "0.0008",
          tickSize = "0.001",
          baseDecimalPlaces = 8,
          initialMarginFraction = 0.2)
  private val ltcPerp =
      valrPairFixture(
          "LTCUSDTPERP",
          "LTC",
          "USDT",
          type = ValrCurrencyPairTypes.FUTURE,
          minBaseAmount = "0.0657",
          minQuoteAmount = "0.05",
          tickSize = "0.01",
          baseDecimalPlaces = 6,
          initialMarginFraction = 0.1)

  private val client =
      FakeValrClient().apply {
        pairs =
            listOf(
                ltcBtc,
                ltcPerp,
                valrPairFixture("ETHBTC", "ETH", "BTC", active = false),
                valrPairFixture("DOGEUSDC", "DOGE", "USDC"),
                valrPairFixture("BTCUSDTOPT", "BTC", "USDT", type = "OPTION"))
        marketOrderTypes =
            listOf(
                ValrMarketOrderTypes("LTCBTC", listOf("MARKET", "LIMIT")),
                ValrMarketOrderTypes("LTCUSDTPERP", listOf("MARKET", "LIMIT")),
                ValrMarketOrderTypes("ETHBTC", listOf("MARKET", "LIMIT")),
                // Only simple buy and sell, so this is not a market.
                ValrMarketOrderTypes("DOGEUSDC", listOf("SIMPLE")),
                ValrMarketOrderTypes("BTCUSDTOPT", listOf("MARKET", "LIMIT")))
      }
  private val testObj = ValrMarkets(client)

  @Test
  fun `the markets are the pairs of the kinds the host has, bar an active one that takes no orders`() {
    val markets = runBlocking { testObj.load() }

    assertThat(markets.map { it.instrument })
        .containsExactly(
            Instrument.Spot("LTC", "BTC"),
            Instrument.Perp("LTC", "USDT"),
            Instrument.Spot("ETH", "BTC"))
    assertThat(markets.map { it.symbol }).containsExactly("LTCBTC", "LTCUSDTPERP", "ETHBTC")
    assertThat(markets.map { it.venueId }.distinct()).containsExactly(VALR_ID)
    assertThat(markets.map { it.untradedClosedOrdersListed }.distinct())
        .containsExactly(UntradedClosedOrdersListed.Temporarily)
  }

  @Test
  fun `the host takes orders on an active pair, and none on one that is not active`() {
    client.pairs = client.pairs + valrPairFixture("XRPZAR", "XRP", "ZAR", active = false)

    val markets = runBlocking { testObj.load() }

    // XRPZAR is not active and VALR lists no order types for it. It is still a market, with a
    // closed status. DOGEUSDC is active but takes only simple orders, so it is not a market.
    assertThat(markets.map { it.symbol to it.status })
        .containsExactly(
            "LTCBTC" to MarketStatus.Open,
            "LTCUSDTPERP" to MarketStatus.Open,
            "ETHBTC" to MarketStatus.Closed,
            "XRPZAR" to MarketStatus.Closed)
  }

  @Test
  fun `a spot market carries the pair's rules, both sizings and a stop limit order`() {
    val spot = runBlocking { testObj.load() }.first()
    val price = PriceConstraints(bd("0.001"))
    val size = SizeConstraints(bd("0.00000001"), min = bd("0.0657"))

    assertThat(spot.contractDetails)
        .isEqualTo(ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, "LTC"))
    assertThat(spot.orderTypes.limit.price).isEqualTo(price)
    assertThat(spot.orderTypes.limit.size).isEqualTo(size)
    assertThat(spot.orderTypes.limit.value).isEqualTo(ValueConstraints(bd("0.0008")))
    assertThat(spot.orderTypes.limit.options)
        .isEqualTo(
            LimitOrderOptionSupport(
                supportsReduceOnly = false,
                supportedTimeInForce =
                    listOf(LimitOrderTif.GTC, LimitOrderTif.IOC, LimitOrderTif.FOK),
                supportsPostOnly = true,
                supportsPositionEffect = false))

    val market = spot.orderTypes.market!!
    val bySizeOrNotional = listOf(MarketOrderSizingType.SIZE, MarketOrderSizingType.NOTIONAL)
    assertThat(market.sizingSupport.buy).isEqualTo(bySizeOrNotional)
    assertThat(market.sizingSupport.sell).isEqualTo(bySizeOrNotional)
    assertThat(market.size).isEqualTo(size)
    assertThat(market.notional).isEqualTo(NotionalConstraints(min = bd("0.0008")))
    assertThat(market.options)
        .isEqualTo(
            MarketOrderOptionSupport(
                supportsReduceOnly = false,
                supportedTimeInForce = listOf(MarketOrderTif.IOC, MarketOrderTif.FOK),
                supportsPositionEffect = false))

    val stop = spot.orderTypes.triggerLimit!!
    val eitherWay = listOf(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)
    assertThat(stop.price).isEqualTo(price)
    assertThat(stop.size).isEqualTo(size)
    assertThat(stop.trigger.price).isEqualTo(price)
    assertThat(stop.trigger.referencePrice)
        .isEqualTo(TriggerReferencePricePolicy.HostSelected(TriggerReferencePrice.LAST_TRADE))
    assertThat(stop.trigger.buyConditions).isEqualTo(eitherWay)
    assertThat(stop.trigger.sellConditions).isEqualTo(eitherWay)
    // On VALR a stop limit order has no post only option, and spot has no reduce only.
    assertThat(stop.options.supportsPostOnly).isEqualTo(false)
    assertThat(stop.options.supportsReduceOnly).isEqualTo(false)
    assertThat(spot.orderTypes.triggerMarket).isNull()

    // Margin on spot is not a market setting, even if the pair has an initial margin fraction.
    assertThat(spot.settingSpecs.leverage).isNull()
    assertThat(spot.settingSpecs.positionMode).isNull()
  }

  @Test
  fun `a perpetual is linear, sized by size only, takes reduce only and has leverage to set`() {
    val perp = runBlocking { testObj.load() }[1]

    assertThat(perp.contractDetails)
        .isEqualTo(ContractDetails(ContractType.LINEAR, "USDT", BigDecimal.ONE, "LTC"))
    assertThat(perp.orderTypes.limit.size.increment).isEqualTo(bd("0.000001"))
    assertThat(perp.orderTypes.limit.options.supportsReduceOnly).isEqualTo(true)
    val market = perp.orderTypes.market!!
    assertThat(market.sizingSupport.buy).containsExactly(MarketOrderSizingType.SIZE)
    assertThat(market.sizingSupport.sell).containsExactly(MarketOrderSizingType.SIZE)
    assertThat(market.size).isNotNull()
    assertThat(market.notional).isNull()
    assertThat(market.options.supportsReduceOnly).isEqualTo(true)
    assertThat(perp.orderTypes.triggerLimit).isNull()
    assertThat(perp.orderTypes.triggerMarket).isNull()

    // An initial margin fraction of a tenth allows up to ten times leverage.
    assertThat(perp.settingSpecs.leverage)
        .isEqualTo(
            MarketLeverageSpec(
                min = BigDecimal.ONE,
                max = BigDecimal.TEN,
                step = BigDecimal.ONE,
                supportsGet = true,
                setEffectScope = MarketSettingEffectScope.MARKET))
    // VALR has no position mode.
    assertThat(perp.settingSpecs.positionMode).isNull()
  }

  @Test
  fun `a perpetual with no initial margin fraction has no leverage to set`() {
    client.pairs = listOf(ltcPerp.copy(initialMarginFraction = null))
    client.marketOrderTypes = null

    assertThat(runBlocking { testObj.load() }.single().settingSpecs.leverage).isNull()
  }

  @Test
  fun `a perpetual that is not active has no leverage to read or set`() {
    client.pairs = client.pairs.map { it.copy(active = false) }

    val perp = runBlocking { testObj.load() }.single { it.instrument is Instrument.Perp }

    assertThat(perp.status).isEqualTo(MarketStatus.Closed)
    assertThat(perp.settingSpecs.leverage).isNull()
  }

  @Test
  fun `leverage tops out at the whole multiple the margin fraction allows, and never under one`() {
    client.marketOrderTypes = null
    client.pairs = listOf(ltcPerp.copy(initialMarginFraction = 0.3))
    assertThat(runBlocking { testObj.load() }.single().settingSpecs.leverage!!.max)
        .isEqualTo(bd("3"))

    client.pairs = listOf(ltcPerp.copy(initialMarginFraction = 2.0))
    assertThat(runBlocking { testObj.load() }.single().settingSpecs.leverage!!.max)
        .isEqualTo(BigDecimal.ONE)
  }

  @Test
  fun `one market is read by its instrument`() {
    val catalogue = MarketCatalogue(load = testObj::load).warmedUp()

    val actual = catalogue.get(Instrument.Spot("LTC", "BTC"))

    assertThat(actual.instrument).isEqualTo(Instrument.Spot("LTC", "BTC"))
    assertThat(actual.orderTypes.limit.price.increment).isEqualTo(bd("0.001"))
  }

  @Test
  fun `the markets are found by a query`() {
    client.pairs = listOf(ltcBtc, valrPairFixture("BTCUSDT", "BTC", "USDT"))
    client.marketOrderTypes = null
    val catalogue = MarketCatalogue(load = testObj::load).warmedUp()

    val actual = catalogue.list(MarketsQuery(base = "BTC")).items

    assertThat(actual.map { it.instrument }).containsExactly(Instrument.Spot("BTC", "USDT"))
  }
}
