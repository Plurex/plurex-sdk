package io.plurex.sdk.provider.valr.venue

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.CursorQueryCapability
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandleSeriesSpec
import io.plurex.sdk.execution.venue.DataSource
import io.plurex.sdk.execution.venue.FundingPeriodsSpec
import io.plurex.sdk.execution.venue.FundingTerms
import io.plurex.sdk.execution.venue.IndicativeFundingSpec
import io.plurex.sdk.execution.venue.MarketIncrements
import io.plurex.sdk.execution.venue.OpenInterestSpec
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.OrderBookL1Spec
import io.plurex.sdk.execution.venue.OrderBookL2Spec
import io.plurex.sdk.execution.venue.PriceSpec
import io.plurex.sdk.execution.venue.PricesSpec
import io.plurex.sdk.execution.venue.StatisticsField
import io.plurex.sdk.execution.venue.StatisticsSpec
import io.plurex.sdk.execution.venue.StatisticsWindow
import io.plurex.sdk.execution.venue.TradesSpec
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.provider.valr.FakeValrMarketData
import io.plurex.sdk.provider.valr.withVenueMarkets
import java.math.BigDecimal
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrVenueMarketsTest {
  private val valr = FakeValrMarketData().withVenueMarkets()
  private val markets = runBlocking { ValrVenueMarkets(valr).load() }

  private fun market(name: String): VenueMarket = markets.first { it.instrument.name() == name }

  private val newestFirst = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)
  private val intervals =
      listOf(
          CandleInterval.MINUTE_1,
          CandleInterval.MINUTE_5,
          CandleInterval.MINUTE_15,
          CandleInterval.MINUTE_30,
          CandleInterval.HOUR_1,
          CandleInterval.HOUR_6,
          CandleInterval.DAY_1)
  private val native = PriceSpec(DataSource.NATIVE, DataSource.NATIVE)

  @Test
  fun `every pair the venue can name is a market, whatever its state, and no other is`() {
    assertThat(markets.map { it.instrument.name() })
        .containsExactly(
            "BTC-ZAR-SPOT",
            "ETH-ZAR-SPOT",
            "BTC-USDT-PERP",
            "ETH-USDT-PERP",
            "BNT-USDC-SPOT",
            "BNB-USDC-SPOT",
            "LTC-BTC-SPOT",
            "XRP-USDT-PERP")
    assertThat(valr.calls)
        .containsExactly("currencyPairs", "orderTypes", "marketSummary", "futuresInfo")
  }

  @Test
  fun `a pair is trading only when it is active and takes more than one type of order`() {
    assertThat(market("BTC-ZAR-SPOT").status).isEqualTo(VenueMarketStatus.Trading)
    assertThat(market("BTC-USDT-PERP").status).isEqualTo(VenueMarketStatus.Trading)
    assertThat(market("BNT-USDC-SPOT").status)
        .isEqualTo(VenueMarketStatus.Other("active, order types: SIMPLE"))
    assertThat(market("BNB-USDC-SPOT").status)
        .isEqualTo(VenueMarketStatus.Other("active, no order types"))
    assertThat(market("LTC-BTC-SPOT").status).isEqualTo(VenueMarketStatus.Other("inactive"))
    assertThat(market("XRP-USDT-PERP").status).isEqualTo(VenueMarketStatus.Other("inactive"))
  }

  @Test
  fun `a spot market is named, sized and quoted as VALR lists the pair`() {
    val market = market("BTC-ZAR-SPOT")

    assertThat(market.instrument).isEqualTo(Instrument.Spot("BTC", "ZAR"))
    assertThat(market.symbol).isEqualTo("BTCZAR")
    assertThat(market.contractDetails)
        .isEqualTo(ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, "BTC"))
    assertThat(market.increments)
        .isEqualTo(MarketIncrements(price = BigDecimal("1"), size = BigDecimal("0.00000001")))
    assertThat(market.fundingTerms).isNull()
    assertThat(market.streamGroup).isEqualTo("trade")
  }

  @Test
  fun `a perpetual is linear, settles in its quote asset and is funded each hour within a cap`() {
    val market = market("ETH-USDT-PERP")

    assertThat(market.symbol).isEqualTo("ETHUSDTPERP")
    assertThat(market.contractDetails)
        .isEqualTo(ContractDetails(ContractType.LINEAR, "USDT", BigDecimal.ONE, "ETH"))
    assertThat(market.increments)
        .isEqualTo(MarketIncrements(price = BigDecimal("0.1"), size = BigDecimal("0.001")))
    assertThat(market.fundingTerms)
        .isEqualTo(FundingTerms(interval = 1.hours, rateCap = BigDecimal("0.01"), rateFloor = null))
  }

  @Test
  fun `a trading spot market has books, trades, prices, statistics and candles, and no funding`() {
    val data = market("BTC-ZAR-SPOT").data

    assertThat(data.orderBookL2)
        .isEqualTo(OrderBookL2Spec(DataSource.NATIVE, 40, DataSource.NATIVE, 40))
    assertThat(data.orderBookL1)
        .isEqualTo(OrderBookL1Spec(DataSource.EMULATED, DataSource.EMULATED))
    assertThat(data.trades)
        .isEqualTo(
            TradesSpec(
                DataSource.NATIVE,
                DataSource.NATIVE,
                supportsTakerSide = true,
                supportsTradeId = true))
    assertThat(data.prices).isEqualTo(PricesSpec(traded = native, mark = native, index = null))
    assertThat(data.statistics)
        .isEqualTo(
            StatisticsSpec(
                window = StatisticsWindow.Rolling(24.hours),
                supportedFields =
                    listOf(
                        StatisticsField.HIGH,
                        StatisticsField.LOW,
                        StatisticsField.PREVIOUS_CLOSE,
                        StatisticsField.VOLUME_BASE,
                        StatisticsField.VOLUME_QUOTE),
                getSource = DataSource.NATIVE,
                subscribeSource = DataSource.NATIVE))
    assertThat(data.candles.traded)
        .isEqualTo(
            CandleSeriesSpec(
                listByInstrument = newestFirst,
                listByInstrumentBefore = newestFirst,
                supportedListIntervals = intervals,
                subscribeSource = DataSource.EMULATED,
                supportedSubscribeIntervals = intervals))
    assertThat(data.candles.mark)
        .isEqualTo(
            CandleSeriesSpec(
                listByInstrument = newestFirst,
                listByInstrumentBefore = newestFirst,
                supportedListIntervals = intervals,
                subscribeSource = null,
                supportedSubscribeIntervals = emptyList()))
    assertThat(data.candles.index).isNull()
    assertThat(data.indicativeFunding).isNull()
    assertThat(data.openInterest).isNull()
    assertThat(data.fundingPeriods).isNull()
  }

  @Test
  fun `a trading perpetual also has its funding and its open interest, read and not followed`() {
    val data = market("BTC-USDT-PERP").data

    assertThat(data.orderBookL2).isEqualTo(market("BTC-ZAR-SPOT").data.orderBookL2)
    assertThat(data.trades).isEqualTo(market("BTC-ZAR-SPOT").data.trades)
    assertThat(data.prices).isEqualTo(PricesSpec(traded = native, mark = native))
    assertThat(data.indicativeFunding)
        .isEqualTo(IndicativeFundingSpec(getSource = DataSource.NATIVE, subscribeSource = null))
    assertThat(data.openInterest)
        .isEqualTo(
            OpenInterestSpec(
                OpenInterestUnit.BASE_ASSET, getSource = DataSource.NATIVE, subscribeSource = null))
    assertThat(data.fundingPeriods).isEqualTo(FundingPeriodsSpec(newestFirst))
  }

  @Test
  fun `an active pair VALR has no summary of has a book and trades, and no price or statistics`() {
    val data = market("BNB-USDC-SPOT").data

    assertThat(data.orderBookL2).isNotNull()
    assertThat(data.trades).isNotNull()
    assertThat(data.prices).isEqualTo(PricesSpec())
    assertThat(data.statistics).isNull()
    assertThat(data.candles.traded?.subscribeSource).isEqualTo(DataSource.EMULATED)
    assertThat(data.candles.mark).isNull()
  }

  @Test
  fun `an inactive pair has only its past, the candles of its trades and a perpetual's funding`() {
    val spot = market("LTC-BTC-SPOT").data
    val perp = market("XRP-USDT-PERP").data

    for (data in listOf(spot, perp)) {
      assertThat(data.orderBookL2).isNull()
      assertThat(data.orderBookL1).isNull()
      assertThat(data.trades).isNull()
      assertThat(data.prices).isEqualTo(PricesSpec())
      assertThat(data.statistics).isNull()
      assertThat(data.indicativeFunding).isNull()
      assertThat(data.openInterest).isNull()
      assertThat(data.candles.mark).isNull()
      assertThat(data.candles.traded)
          .isEqualTo(
              CandleSeriesSpec(
                  listByInstrument = newestFirst,
                  listByInstrumentBefore = newestFirst,
                  supportedListIntervals = intervals))
      assertThat(data.candles.traded!!.supportedSubscribeIntervals).isEmpty()
    }
    assertThat(spot.fundingPeriods).isNull()
    assertThat(perp.fundingPeriods).isEqualTo(FundingPeriodsSpec(newestFirst))
    assertThat(market("XRP-USDT-PERP").fundingTerms).isNotNull()
  }
}
