package io.plurex.sdk.provider.bybit.host.markets

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketLeverageSpec
import io.plurex.sdk.execution.MarketOrderSizingType
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketPositionModeSpec
import io.plurex.sdk.execution.MarketSettingEffectScope
import io.plurex.sdk.execution.MarketSettingSpecs
import io.plurex.sdk.execution.MarketStatus
import io.plurex.sdk.execution.NotionalConstraints
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.SizeConstraints
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.TriggerReferencePricePolicy
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.FakeBybitV5Client
import io.plurex.sdk.provider.bybit.client.*
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

internal class BybitMarketsTest {
  private val client = FakeBybitV5Client()
  private val testObj = BybitMarkets(client)

  private val btcUsdtPerp =
      BybitInstrument(
          symbol = "BTCUSDT",
          baseCoin = "BTC",
          quoteCoin = "USDT",
          settleCoin = "USDT",
          status = BybitV5InstrumentStatus.Trading,
          contractType = BybitContractType.LinearPerpetual,
          lotSizeFilter =
              BybitSizeFilter(
                  qtyStep = BigDecimal("0.00001"),
                  minOrderQty = BigDecimal("0.0001"),
                  minNotionalValue = BigDecimal("5")),
          priceFilter = BybitPriceFilter(tickSize = BigDecimal("0.1")),
          leverageFilter =
              BybitV5LeverageFilter(
                  minLeverage = BigDecimal("1"),
                  maxLeverage = BigDecimal("100"),
                  leverageStep = BigDecimal("0.01")))

  private val btcUsdcSpot =
      BybitInstrument(
          symbol = "BTCUSDC",
          baseCoin = "BTC",
          quoteCoin = "USDC",
          settleCoin = "USDC",
          status = BybitV5InstrumentStatus.Trading,
          lotSizeFilter =
              BybitSizeFilter(
                  qtyStep = BigDecimal("0.001"),
                  quotePrecision = BigDecimal("0.0001"),
                  minOrderAmt = BigDecimal("5")),
          priceFilter = BybitPriceFilter(BigDecimal("0.1")))

  private fun load(): List<Market> = runBlocking { testObj.load() }

  @Test
  fun `a USDT perpetual`() {
    client.instruments = mapOf(BybitProductType.linear to listOf(btcUsdtPerp))

    val market = load().single()

    assertThat(market.instrument).isEqualTo(Instrument.Perp("BTC", "USDT"))
    assertThat(market.symbol).isEqualTo("BTCUSDT")
    assertThat(market.contractDetails)
        .isEqualTo(ContractDetails(ContractType.LINEAR, "USDT", BigDecimal.ONE, "BTC"))
    assertThat(market.orderTypes.limit.value.min).isEqualTo(BigDecimal("5"))
    assertThat(market.orderTypes.limit.price.increment).isEqualTo(BigDecimal("0.1"))
    assertThat(market.orderTypes.limit.size.increment).isEqualTo(BigDecimal("0.00001"))
    assertThat(market.orderTypes.limit.size.min).isEqualTo(BigDecimal("0.0001"))
    assertThat(market.orderTypes.limit.options.supportedTimeInForce)
        .containsExactly(LimitOrderTif.GTC, LimitOrderTif.IOC, LimitOrderTif.FOK)
    assertThat(market.orderTypes.limit.options.supportsPostOnly).isEqualTo(true)
    assertThat(market.orderTypes.limit.options.supportsReduceOnly).isEqualTo(true)
    assertThat(market.orderTypes.limit.options.supportsPositionEffect).isEqualTo(true)
    assertThat(market.orderTypes.market!!.options.supportedTimeInForce)
        .isEqualTo(listOf(MarketOrderTif.IOC))
    assertThat(market.orderTypes.market!!.options.supportsReduceOnly).isEqualTo(true)
    assertThat(market.orderTypes.market!!.sizingSupport.buy)
        .isEqualTo(listOf(MarketOrderSizingType.SIZE))
    assertThat(market.orderTypes.market!!.sizingSupport.sell)
        .isEqualTo(listOf(MarketOrderSizingType.SIZE))
    assertThat(market.orderTypes.market!!.size)
        .isEqualTo(SizeConstraints(BigDecimal("0.00001"), BigDecimal("0.0001")))
    assertThat(market.orderTypes.market!!.notional).isNull()
    assertThat(market.orderTypes.triggerLimit!!.trigger.price.increment)
        .isEqualTo(BigDecimal("0.1"))
    assertThat(market.orderTypes.triggerMarket!!.trigger.price.increment)
        .isEqualTo(BigDecimal("0.1"))
    assertThat(market.orderTypes.triggerMarket!!.trigger.referencePrice)
        .isEqualTo(
            TriggerReferencePricePolicy.UserSelectable(
                listOf(
                    TriggerReferencePrice.LAST_TRADE,
                    TriggerReferencePrice.INDEX,
                    TriggerReferencePrice.MARK)))
    assertThat(market.orderTypes.triggerLimit!!.trigger.buyConditions)
        .containsExactly(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)
    assertThat(market.orderTypes.triggerLimit!!.trigger.sellConditions)
        .containsExactly(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)
    assertThat(market.settingSpecs)
        .isEqualTo(
            MarketSettingSpecs(
                leverage =
                    MarketLeverageSpec(
                        min = BigDecimal("1"),
                        max = BigDecimal("100"),
                        step = BigDecimal("0.01"),
                        supportsGet = true,
                        setEffectScope = MarketSettingEffectScope.MARKET),
                positionMode =
                    MarketPositionModeSpec(
                        supportedModes = listOf(PositionMode.NETTING, PositionMode.HEDGING),
                        supportsGet = true,
                        setEffectScope = MarketSettingEffectScope.MARKET)))
  }

  @Test
  fun `spot trigger reference is last trade and USDC mode is fixed netting`() {
    client.instruments =
        mapOf(
            BybitProductType.spot to listOf(btcUsdcSpot),
            BybitProductType.linear to
                listOf(
                    btcUsdcSpot.copy(
                        symbol = "BTCPERP", contractType = BybitContractType.LinearPerpetual)))

    val markets = load()

    val spot = markets.single { it.instrument is Instrument.Spot }
    assertThat(markets.map { it.untradedClosedOrdersListed }.distinct())
        .containsExactly(UntradedClosedOrdersListed.Temporarily)
    assertThat(spot.instrument).isEqualTo(Instrument.Spot("BTC", "USDC"))
    assertThat(spot.symbol).isEqualTo("BTCUSDC")
    assertThat(spot.contractDetails)
        .isEqualTo(ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, "BTC"))
    assertThat(spot.orderTypes.triggerLimit!!.trigger.referencePrice)
        .isEqualTo(
            TriggerReferencePricePolicy.UserSelectable(listOf(TriggerReferencePrice.LAST_TRADE)))
    assertThat(spot.orderTypes.market!!.notional)
        .isEqualTo(NotionalConstraints(increment = BigDecimal("0.0001"), min = BigDecimal("5")))
    assertThat(spot.orderTypes.market!!.sizingSupport.buy)
        .containsExactly(MarketOrderSizingType.SIZE, MarketOrderSizingType.NOTIONAL)
    assertThat(spot.orderTypes.limit.options.supportsReduceOnly).isEqualTo(false)
    assertThat(spot.orderTypes.limit.options.supportsPositionEffect).isEqualTo(false)
    assertThat(spot.settingSpecs).isEqualTo(MarketSettingSpecs())

    val perp = markets.single { it.instrument is Instrument.Perp }
    assertThat(perp.symbol).isEqualTo("BTCPERP")
    assertThat(perp.orderTypes.limit.options.supportsPositionEffect).isEqualTo(false)
    assertThat(perp.settingSpecs.positionMode!!.supportedModes)
        .isEqualTo(listOf(PositionMode.NETTING))
    assertThat(perp.settingSpecs.positionMode!!.setEffectScope).isNull()
    // Bybit gave this one no leverage filter, so the market has no leverage setting.
    assertThat(perp.settingSpecs.leverage).isNull()
  }

  @Test
  fun `spot sizes are on the base precision when Bybit gives one`() {
    client.instruments =
        mapOf(
            BybitProductType.spot to
                listOf(
                    btcUsdcSpot.copy(
                        lotSizeFilter =
                            btcUsdcSpot.lotSizeFilter.copy(
                                basePrecision = BigDecimal("0.000001")))))

    assertThat(load().single().orderTypes.limit.size.increment).isEqualTo(BigDecimal("0.000001"))
  }

  @Test
  fun `an inverse perpetual is sized in its quote and settled in what Bybit says`() {
    client.instruments =
        mapOf(
            BybitProductType.inverse to
                listOf(
                    btcUsdtPerp.copy(
                        symbol = "BTCUSD",
                        quoteCoin = "USD",
                        settleCoin = "BTC",
                        contractType = BybitContractType.InversePerpetual)))

    val market = load().single()

    assertThat(market.instrument).isEqualTo(Instrument.PerpInv("BTC", "USD"))
    assertThat(market.contractDetails)
        .isEqualTo(ContractDetails(ContractType.INVERSE, "BTC", BigDecimal.ONE, "USD"))
    assertThat(market.settingSpecs.positionMode!!.supportedModes)
        .isEqualTo(listOf(PositionMode.NETTING))
    assertThat(market.settingSpecs.leverage!!.max).isEqualTo(BigDecimal("100"))
  }

  @Test
  fun `a market Bybit lists without a size increment or a settlement coin cannot be used`() {
    fun codeOfLoading(perp: BybitInstrument): String? {
      client.instruments = mapOf(BybitProductType.linear to listOf(perp))
      return (runCatching { load() }.exceptionOrNull() as? ExecutionHostException)?.error?.code
    }

    assertThat(codeOfLoading(btcUsdtPerp.copy(lotSizeFilter = BybitSizeFilter())))
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(codeOfLoading(btcUsdtPerp.copy(settleCoin = null)))
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `every spot market and perpetual Bybit lists is a market on Bybit's venue, and dated futures are not`() {
    client.instruments =
        mapOf(
            BybitProductType.spot to
                listOf(
                    btcUsdcSpot,
                    btcUsdcSpot.copy(symbol = "ETHUSDC", baseCoin = "ETH", status = null),
                    btcUsdcSpot.copy(
                        symbol = "SOLUSDC",
                        baseCoin = "SOL",
                        status = BybitV5InstrumentStatus.PreLaunch)),
            BybitProductType.linear to
                listOf(
                    btcUsdtPerp,
                    btcUsdtPerp.copy(
                        symbol = "BTCUSDT-26DEC26", contractType = BybitContractType.LinearFutures),
                    btcUsdtPerp.copy(
                        symbol = "ETHUSDT",
                        baseCoin = "ETH",
                        status = BybitV5InstrumentStatus.Closed)),
            BybitProductType.inverse to
                listOf(
                    btcUsdtPerp.copy(
                        symbol = "BTCUSDZ26",
                        quoteCoin = "USD",
                        settleCoin = "BTC",
                        contractType = BybitContractType.InverseFutures)))

    val markets = load()

    assertThat(markets.map { it.symbol to it.status })
        .containsExactly(
            "BTCUSDC" to MarketStatus.Open,
            "ETHUSDC" to MarketStatus.Other("not given"),
            "SOLUSDC" to MarketStatus.Other("PreLaunch"),
            "BTCUSDT" to MarketStatus.Open,
            "ETHUSDT" to MarketStatus.Closed)
    assertThat(markets.map { it.venueId }.distinct()).containsExactly(BYBIT_ID)
  }

  @Test
  fun `the host takes orders on what is trading, and no other word of Bybit's is read as open`() {
    assertThat(bybitHostStatus(BybitV5InstrumentStatus.Trading)).isEqualTo(MarketStatus.Open)
    assertThat(bybitHostStatus(BybitV5InstrumentStatus.Delivering)).isEqualTo(MarketStatus.Closed)
    assertThat(bybitHostStatus(BybitV5InstrumentStatus.Closed)).isEqualTo(MarketStatus.Closed)
    assertThat(bybitHostStatus(BybitV5InstrumentStatus.PreLaunch))
        .isEqualTo(MarketStatus.Other("PreLaunch"))
    assertThat(bybitHostStatus(BybitV5InstrumentStatus.PendingOpen))
        .isEqualTo(MarketStatus.Other("PendingOpen"))
    assertThat(bybitHostStatus("Settling")).isEqualTo(MarketStatus.Other("Settling"))
    assertThat(bybitHostStatus("trading")).isEqualTo(MarketStatus.Other("trading"))
    assertThat(bybitHostStatus(" ")).isEqualTo(MarketStatus.Other("not given"))
    assertThat(bybitHostStatus(null)).isEqualTo(MarketStatus.Other("not given"))
  }
}
