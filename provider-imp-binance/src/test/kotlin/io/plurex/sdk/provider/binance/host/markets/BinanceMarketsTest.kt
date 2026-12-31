package io.plurex.sdk.provider.binance.host.markets

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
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
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import io.plurex.sdk.execution.name
import io.plurex.sdk.provider.binance.BINANCE_ID
import io.plurex.sdk.provider.binance.FakeBinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.isNumber
import io.plurex.sdk.provider.binance.warmMarkets
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/** Tests the host's markets, with exchange information recorded from Binance's production API. */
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
    assertThat(markets.map { it.untradedClosedOrdersListed }.distinct())
        .containsExactly(UntradedClosedOrdersListed.Temporarily)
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
    // The market order filter has no step, so the step for limit orders applies.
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
    // Binance also has good till date, but the SDK does not, so it is not offered.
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
  fun `a futures market's trigger orders say which price they wait on, either way for either side`() {
    for (name in listOf("BTC-USDT-PERP", "BTC-USD-PERPINV")) {
      val types = market(name).orderTypes
      val triggerLimit = types.triggerLimit!!
      val triggerMarket = types.triggerMarket!!
      val either = listOf(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)

      for (trigger in listOf(triggerLimit.trigger, triggerMarket.trigger)) {
        assertThat(trigger.referencePrice)
            .isEqualTo(
                TriggerReferencePricePolicy.UserSelectable(
                    listOf(TriggerReferencePrice.LAST_TRADE, TriggerReferencePrice.MARK)))
        assertThat(trigger.buyConditions).isEqualTo(either)
        assertThat(trigger.sellConditions).isEqualTo(either)
        assertThat(trigger.price).isEqualTo(types.limit.price)
      }
      assertThat(triggerLimit.options).isEqualTo(types.limit.options)
      assertThat(triggerMarket.sizingSupport.buy).containsExactly(MarketOrderSizingType.SIZE)
      assertThat(triggerMarket.options.supportsReduceOnly).isTrue()
    }
  }

  @Test
  fun `a futures market has leverage and a position mode`() {
    for (name in listOf("BTC-USDT-PERP", "BTC-USD-PERPINV")) {
      val market = market(name)
      val leverage = market.settingSpecs.leverage!!
      assertThat(leverage.min).isNumber("1")
      // This is the highest maximum of any Binance symbol. A symbol's own maximum is sent only to
      // an account.
      assertThat(leverage.max).isNumber("150")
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
  fun `a symbol is read back by its name, on the API it is of, and nothing is asked`() {
    val testObj = warmMarkets(binance)
    val reads = binance.reads
    runBlocking {
      assertThat(testObj.named(BinanceProduct.spot, "BTCUSDT")?.instrument)
          .isEqualTo(Instrument.Spot("BTC", "USDT"))
      val linear = testObj.named(BinanceProduct.usdm, "BTCUSDT")
      assertThat(linear?.instrument).isEqualTo(Instrument.Perp("BTC", "USDT"))
      assertThat(linear?.settlementAsset).isEqualTo("USDT")
      val inverse = testObj.named(BinanceProduct.coinm, "BTCUSD_PERP")
      assertThat(inverse?.settlementAsset).isEqualTo("BTC")
      assertThat(testObj.named(Instrument.PerpInv("BTC", "USD")).symbol).isEqualTo("BTCUSD_PERP")
      assertThat(testObj.list(MarketsQuery(), null).items.size).isEqualTo(9)
    }
    assertThat(binance.reads).isEqualTo(reads)
    assertThat(binance.spotAskedAbout).isEmpty()
  }

  @Test
  fun `a dated future is left out, and so is a symbol of an asset the contract cannot name`() {
    binance.lists(BinanceProduct.spot, "A COIN")
    val testObj = warmMarkets(binance)
    runBlocking {
      assertThat(testObj.named(BinanceProduct.usdm, "BTCUSDT_261225")).isNull()
      assertThat(testObj.named(BinanceProduct.spot, "A COINUSDT")).isNull()
    }
    // Binance lists both symbols, so no further request is made for either.
    assertThat(binance.spotAskedAbout).isEmpty()
  }

  @Test
  fun `a coin named in another script than the Latin is listed, and found by its name`() {
    binance.lists(BinanceProduct.spot, "币安人生")
    binance.lists(BinanceProduct.usdm, "币安人生")
    val testObj = warmMarkets(binance)
    runBlocking {
      assertThat(testObj.named(BinanceProduct.spot, "币安人生USDT")?.instrument)
          .isEqualTo(Instrument.Spot("币安人生", "USDT"))
      assertThat(testObj.list(MarketsQuery(search = "人生 perp"), null).items.map { it.symbol })
          .containsExactly("币安人生USDT")
    }
  }

  @Test
  fun `a symbol listed since the markets were loaded is asked about once, spot's alone and a futures API's with the rest`() {
    val testObj = warmMarkets(binance)
    binance.lists(BinanceProduct.spot, "NEW")
    binance.lists(BinanceProduct.usdm, "NEW")
    val reads = binance.reads

    repeat(3) {
      runBlocking {
        assertThat(testObj.named(BinanceProduct.spot, "NEWUSDT")?.instrument)
            .isEqualTo(Instrument.Spot("NEW", "USDT"))
        assertThat(testObj.named(BinanceProduct.usdm, "NEWUSDT")?.instrument)
            .isEqualTo(Instrument.Perp("NEW", "USDT"))
      }
    }

    assertThat(binance.spotAskedAbout).containsExactly("NEWUSDT")
    assertThat(binance.reads).isEqualTo(reads + 1)
    assertThat(testObj.named(Instrument.Perp("NEW", "USDT")).symbol).isEqualTo("NEWUSDT")
  }

  @Test
  fun `a symbol Binance does not list is a failure that names it, and is asked about once a minute`() {
    val time = TestTimeSource()
    val testObj = warmMarkets(binance, timeSource = time)
    val reads = binance.reads
    fun refused(product: BinanceProduct) =
        (runCatching { runBlocking { testObj.named(product, "GONEUSDT") } }.exceptionOrNull()
                as ExecutionHostException)
            .error

    repeat(3) {
      assertThat(refused(BinanceProduct.spot))
          .isEqualTo(
              ExecutionError(
                  ErrorCodes.UPSTREAM_FAILURE,
                  "The account has an order or a position in GONEUSDT (spot), and Binance does not list it as a market this host knows"))
      assertThat(refused(BinanceProduct.usdm).code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    }
    assertThat(binance.spotAskedAbout).containsExactly("GONEUSDT")
    assertThat(binance.reads).isEqualTo(reads + 1)

    binance.lists(BinanceProduct.spot, "GONE")
    binance.lists(BinanceProduct.usdm, "GONE")
    time += 1.minutes
    runBlocking {
      assertThat(testObj.named(BinanceProduct.spot, "GONEUSDT")).isNotNull()
      assertThat(testObj.named(BinanceProduct.usdm, "GONEUSDT")).isNotNull()
    }
  }

  @Test
  fun `asking a futures API about one symbol is no answer about another listed since`() {
    val testObj = warmMarkets(binance)
    runCatching { runBlocking { testObj.named(BinanceProduct.usdm, "GONEUSDT") } }
    binance.lists(BinanceProduct.usdm, "NEW")

    assertThat(runBlocking { testObj.named(BinanceProduct.usdm, "NEWUSDT") }?.instrument)
        .isEqualTo(Instrument.Perp("NEW", "USDT"))
  }

  @Test
  fun `calls that wait for one answer share it when it is a failure, and it stands for a few seconds`() {
    val time = TestTimeSource()
    val testObj = warmMarkets(binance, timeSource = time)
    val reads = binance.reads
    binance.fails = ExecutionHostException(ExecutionError(ErrorCodes.RATE_LIMITED, "Too many"))
    binance.takes = 50.milliseconds
    suspend fun asked(product: BinanceProduct) = runCatching { testObj.named(product, "NEWUSDT") }

    val refused = runBlocking { List(5) { async { asked(BinanceProduct.usdm) } }.awaitAll() }

    assertThat(refused.map { (it.exceptionOrNull() as ExecutionHostException).error.code })
        .isEqualTo(List(5) { ErrorCodes.RATE_LIMITED })
    assertThat(binance.reads).isEqualTo(reads + 1)

    binance.fails = null
    binance.lists(BinanceProduct.usdm, "NEW")
    time += 5.seconds
    assertThat(runBlocking { asked(BinanceProduct.usdm) }.getOrNull()).isNotNull()
  }

  @Test
  fun `a perpetual Binance is closing down is still one`() {
    binance.lists(BinanceProduct.usdm, "OLD") { copy(contractType = "PERPETUAL_DELIVERING") }

    assertThat(runBlocking { warmMarkets(binance).named(BinanceProduct.usdm, "OLDUSDT") })
        .isNotNull()
  }

  @Test
  fun `a symbol of a kind of contract not known here keeps the name it had, and is a failure where it had none`() {
    binance.lists(BinanceProduct.usdm, "OLD")
    val testObj = warmMarkets(binance)
    binance.lists(BinanceProduct.usdm, "OLD") { copy(contractType = "SOMETHING_NEW") }
    binance.lists(BinanceProduct.usdm, "ODD") { copy(contractType = "SOMETHING_NEW") }

    val odd = runCatching { runBlocking { testObj.named(BinanceProduct.usdm, "ODDUSDT") } }

    assertThat((odd.exceptionOrNull() as ExecutionHostException).error.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(runBlocking { testObj.named(BinanceProduct.usdm, "OLDUSDT") }).isNotNull()
  }

  @Test
  fun `history asks nothing about a symbol that is not known`() {
    val testObj = warmMarkets(binance)
    val reads = binance.reads

    assertThat(testObj.ifKnown(BinanceProduct.usdm, "GONEUSDT")).isNull()

    assertThat(binance.reads).isEqualTo(reads)
  }

  @Test
  fun `an instrument Binance has no symbol of is not found`() {
    val refused = runCatching { warmMarkets(binance).named(Instrument.Spot("GONE", "USDT")) }

    assertThat((refused.exceptionOrNull() as ExecutionHostException).error.code)
        .isEqualTo(ErrorCodes.NOT_FOUND)
  }
}
