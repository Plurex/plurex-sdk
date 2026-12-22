package io.plurex.sdk.provider.binance.host.markets

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketOrderSizingType
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSettingEffectScope
import io.plurex.sdk.execution.MarketStatus
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.TriggerReferencePricePolicy
import io.plurex.sdk.execution.name
import io.plurex.sdk.provider.binance.BINANCE_ID
import io.plurex.sdk.provider.binance.FakeBinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.isNumber
import io.plurex.sdk.provider.binance.warmMarkets
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/** The host's markets, from exchange information recorded from Binance's production. */
class BinanceMarketsTest {
  private val binance = FakeBinanceExchangeInfo()
  private val markets = runBlocking { BinanceMarkets(binance).load() }

  private fun market(name: String): Market = markets.single { it.instrument.name() == name }

  @Test
  fun `the host lists spot and the perpetuals, and no dated future`() {
    assertThat(markets.map { it.instrument.name() })
        .containsExactlyInAnyOrder(
            "ETH-BTC-SPOT",
            "NEO-BTC-SPOT",
            "BTC-USDT-SPOT",
            "BTC-USDT-PERP",
            "OMG-USDT-PERP",
            "GAIB-USDT-PERP",
            "XAU-USDT-PERP",
            "BTC-USD-PERPINV",
            "ETH-USD-PERPINV",
        )
    assertThat(markets.map { it.venueId }.distinct()).containsExactly(BINANCE_ID)
  }

  @Test
  fun `a host made for some of the APIs lists those alone`() {
    val spot = runBlocking { BinanceMarkets(binance, setOf(BinanceProduct.spot)).load() }
    assertThat(spot.map { it.instrument.name() })
        .containsExactlyInAnyOrder("ETH-BTC-SPOT", "NEO-BTC-SPOT", "BTC-USDT-SPOT")
  }

  @Test
  fun `a spot market's rules are its filters`() {
    val market = market("BTC-USDT-SPOT")
    val limit = market.orderTypes.limit

    assertThat(market.symbol).isEqualTo("BTCUSDT")
    assertThat(market.status).isEqualTo(MarketStatus.Open)
    assertThat(market.contractDetails.contractType).isEqualTo(ContractType.SPOT)
    assertThat(limit.price.increment).isNumber("0.01")
    assertThat(limit.size.increment).isNumber("0.00001")
    assertThat(limit.size.min).isNumber("0.00001")
    assertThat(limit.value.min).isNumber("5")
    assertThat(limit.options.supportedTimeInForce)
        .containsExactly(LimitOrderTif.GTC, LimitOrderTif.IOC, LimitOrderTif.FOK)
    assertThat(limit.options.supportsPostOnly).isTrue()
    assertThat(limit.options.supportsReduceOnly).isFalse()
    assertThat(limit.options.supportsPositionEffect).isFalse()
    assertThat(market.settingSpecs.leverage).isNull()
    assertThat(market.settingSpecs.positionMode).isNull()
  }

  @Test
  fun `a spot market order is sized in either asset, and fills at once or not at all`() {
    val spec = market("BTC-USDT-SPOT").orderTypes.market!!

    assertThat(spec.sizingSupport.buy)
        .containsExactly(MarketOrderSizingType.SIZE, MarketOrderSizingType.NOTIONAL)
    assertThat(spec.sizingSupport.sell)
        .containsExactly(MarketOrderSizingType.SIZE, MarketOrderSizingType.NOTIONAL)
    // The market lot states no step of its own, so the limit order's is the market order's.
    assertThat(spec.size!!.increment).isNumber("0.00001")
    assertThat(spec.size!!.min).isNumber("0.00001")
    assertThat(spec.notional!!.increment).isNumber("0.00000001")
    assertThat(spec.notional!!.min).isNumber("5")
    assertThat(spec.options.supportedTimeInForce).containsExactly(MarketOrderTif.IOC)
  }

  @Test
  fun `spot's trigger orders wait on the last trade, either way for either side`() {
    val types = market("BTC-USDT-SPOT").orderTypes
    val triggerLimit = types.triggerLimit!!
    val triggerMarket = types.triggerMarket!!
    val either = listOf(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)

    assertThat(triggerLimit.trigger.referencePrice)
        .isEqualTo(TriggerReferencePricePolicy.HostSelected(TriggerReferencePrice.LAST_TRADE))
    assertThat(triggerLimit.trigger.buyConditions).isEqualTo(either)
    assertThat(triggerLimit.trigger.sellConditions).isEqualTo(either)
    assertThat(triggerLimit.trigger.price.increment).isNumber("0.01")
    assertThat(triggerLimit.options.supportsPostOnly).isFalse()
    assertThat(triggerMarket.sizingSupport.buy).containsExactly(MarketOrderSizingType.SIZE)
    assertThat(triggerMarket.notional).isNull()
  }

  @Test
  fun `a linear perpetual's rules are its filters, with what a futures order can say`() {
    val market = market("BTC-USDT-PERP")
    val limit = market.orderTypes.limit

    assertThat(market.symbol).isEqualTo("BTCUSDT")
    assertThat(market.contractDetails.contractType).isEqualTo(ContractType.LINEAR)
    assertThat(market.contractDetails.settlementAsset).isEqualTo("USDT")
    assertThat(limit.price.increment).isNumber("0.1")
    assertThat(limit.size.increment).isNumber("0.001")
    assertThat(limit.value.min).isNumber("50")
    // Good till a date is Binance's alone, and is not offered.
    assertThat(limit.options.supportedTimeInForce)
        .containsExactly(LimitOrderTif.GTC, LimitOrderTif.IOC, LimitOrderTif.FOK)
    assertThat(limit.options.supportsPostOnly).isTrue()
    assertThat(limit.options.supportsReduceOnly).isTrue()
    assertThat(limit.options.supportsPositionEffect).isTrue()
    assertThat(market.orderTypes.market!!.sizingSupport.buy)
        .containsExactly(MarketOrderSizingType.SIZE)
    assertThat(market.orderTypes.market!!.notional).isNull()
  }

  @Test
  fun `a futures market declares no trigger orders, and has leverage and a position mode`() {
    for (name in listOf("BTC-USDT-PERP", "BTC-USD-PERPINV")) {
      val market = market(name)
      assertThat(market.orderTypes.triggerLimit).isNull()
      assertThat(market.orderTypes.triggerMarket).isNull()
      val leverage = market.settingSpecs.leverage!!
      assertThat(leverage.min).isNumber("1")
      assertThat(leverage.max).isNumber("125")
      assertThat(leverage.setEffectScope).isEqualTo(MarketSettingEffectScope.MARKET)
      val mode = market.settingSpecs.positionMode!!
      assertThat(mode.supportedModes).containsExactly(PositionMode.NETTING, PositionMode.HEDGING)
      assertThat(mode.setEffectScope).isEqualTo(MarketSettingEffectScope.ACCOUNT)
    }
  }

  @Test
  fun `an inverse perpetual is sized in contracts of the quote asset, with no least value`() {
    val market = market("BTC-USD-PERPINV")

    assertThat(market.symbol).isEqualTo("BTCUSD_PERP")
    assertThat(market.contractDetails.contractType).isEqualTo(ContractType.INVERSE)
    assertThat(market.contractDetails.settlementAsset).isEqualTo("BTC")
    assertThat(market.contractDetails.contractSize).isNumber("100")
    assertThat(market.orderTypes.limit.size.increment).isNumber("1")
    assertThat(market.orderTypes.limit.value.min).isNull()
  }

  @Test
  fun `only a symbol that is trading is open, and a word Binance does not document is kept`() {
    assertThat(market("NEO-BTC-SPOT").status).isEqualTo(MarketStatus.Closed)
    assertThat(market("OMG-USDT-PERP").status).isEqualTo(MarketStatus.Closed)
    assertThat(market("GAIB-USDT-PERP").status).isEqualTo(MarketStatus.Other("PENDING_TRADING"))
    assertThat(market("XAU-USDT-PERP").status).isEqualTo(MarketStatus.Open)
    assertThat(binanceHostStatus(null)).isEqualTo(MarketStatus.Other("not given"))
  }

  @Test
  fun `a symbol is read back as its market, on the API it is of`() {
    val testObj = warmMarkets(binance)
    runBlocking {
      assertThat(testObj.named(BinanceProduct.spot, "BTCUSDT")?.instrument)
          .isEqualTo(Instrument.Spot("BTC", "USDT"))
      assertThat(testObj.named(BinanceProduct.usdm, "BTCUSDT")?.instrument)
          .isEqualTo(Instrument.Perp("BTC", "USDT"))
      assertThat(testObj.named(BinanceProduct.coinm, "BTCUSD_PERP")).isNotNull()
      // A dated future is none of the host's.
      assertThat(testObj.named(BinanceProduct.usdm, "BTCUSDT_261225")).isNull()
      assertThat(testObj.list(MarketsQuery(), null).items.size).isEqualTo(9)
    }
  }
}
