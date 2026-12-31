package io.plurex.sdk.provider.bybit.venue

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.CursorResultOrdering
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.DataSource
import io.plurex.sdk.execution.venue.FundingTerms
import io.plurex.sdk.execution.venue.MarketIncrements
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.StatisticsField
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketData
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.provider.bybit.FakeBybitMarketData
import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5InstrumentStatus
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.host.markets.contractDetails
import io.plurex.sdk.provider.bybit.withVenueMarkets
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class BybitVenueMarketsTest {
  private val bybit = FakeBybitMarketData().apply { withVenueMarkets() }
  private val markets = runBlocking { BybitVenueMarkets(bybit).load() }

  private fun market(name: String): VenueMarket = markets.single { it.instrument.name() == name }

  @Test
  fun `every market Bybit lists that an instrument names is listed, whatever its status`() {
    assertThat(markets.map { it.instrument.name() })
        .containsExactlyInAnyOrder(
            "BTC-USDT-SPOT",
            "ETH-USDT-SPOT",
            "BTC-USDT-PERP",
            "ETH-USDT-PERP",
            "BTC-USDT-FUT_20261225",
            "NEW-USDT-PERP",
            "OLD-USDT-PERP",
            "BTC-USD-PERPINV",
            "ETH-USD-PERPINV",
            "BTC-USD-FUTINV_20261225",
        )
    // The market with an undocumented status is missing, because none of these requests lists it.
    assertThat(bybit.calls)
        .containsExactly(
            "getInstruments spot null",
            "getInstruments linear null",
            "getInstruments linear PreLaunch",
            "getInstruments linear Delivering",
            "getInstruments linear Closed",
            "getInstruments inverse null",
            "getInstruments inverse PreLaunch",
            "getInstruments inverse Delivering",
            "getInstruments inverse Closed",
        )
  }

  @Test
  fun `a dated future is named by the day Bybit delivers it`() {
    assertThat(market("BTC-USDT-FUT_20261225").instrument)
        .isEqualTo(Instrument.Future("BTC", "USDT", LocalDate.of(2026, 12, 25)))
    assertThat(market("BTC-USD-FUTINV_20261225").instrument)
        .isEqualTo(Instrument.FutureInv("BTC", "USD", LocalDate.of(2026, 12, 25)))
    assertThat(market("BTC-USD-FUTINV_20261225").symbol).isEqualTo("BTCUSDZ26")
  }

  @Test
  fun `an entry no instrument names, or with no grid, is left out`() {
    val perp = bybit.instruments.getValue(BybitProductType.linear).first()

    assertThat(perp.copy(contractType = null).toVenueMarket(BybitProductType.linear)).isNull()
    assertThat(
            perp
                .copy(contractType = BybitContractType.LinearFutures, deliveryTime = 0)
                .toVenueMarket(BybitProductType.linear))
        .isNull()
    assertThat(perp.toVenueMarket(BybitProductType.option)).isNull()
    assertThat(perp.copy(settleCoin = null).toVenueMarket(BybitProductType.linear)).isNull()
    assertThat(
            perp
                .copy(lotSizeFilter = perp.lotSizeFilter.copy(qtyStep = null))
                .toVenueMarket(BybitProductType.linear))
        .isNull()
  }

  @Test
  fun `a market Bybit gives under two statuses is taken as it was first given`() {
    val perp = bybit.instruments.getValue(BybitProductType.linear).first()
    bybit.instruments =
        mapOf(
            BybitProductType.linear to
                listOf(perp, perp.copy(status = BybitV5InstrumentStatus.Closed)))

    val listed = runBlocking { BybitVenueMarkets(bybit).load() }

    assertThat(listed.map { it.status }).containsExactly(VenueMarketStatus.Trading)
  }

  @Test
  fun `Bybit's word for a market's status is read, and none but Trading as trading`() {
    assertThat(bybitVenueStatus("Trading")).isEqualTo(VenueMarketStatus.Trading)
    assertThat(bybitVenueStatus("Delivering")).isEqualTo(VenueMarketStatus.Settling)
    assertThat(bybitVenueStatus("Closed")).isEqualTo(VenueMarketStatus.Delisted)
    assertThat(bybitVenueStatus("PreLaunch")).isEqualTo(VenueMarketStatus.Other("PreLaunch"))
    assertThat(bybitVenueStatus("PendingOpen")).isEqualTo(VenueMarketStatus.Other("PendingOpen"))
    assertThat(bybitVenueStatus("Settling")).isEqualTo(VenueMarketStatus.Other("Settling"))
    assertThat(bybitVenueStatus("trading")).isEqualTo(VenueMarketStatus.Other("trading"))
    assertThat(bybitVenueStatus("")).isEqualTo(VenueMarketStatus.Other("not given"))
    assertThat(bybitVenueStatus(null)).isEqualTo(VenueMarketStatus.Other("not given"))

    assertThat(market("NEW-USDT-PERP").status).isEqualTo(VenueMarketStatus.Other("PreLaunch"))
    assertThat(market("OLD-USDT-PERP").status).isEqualTo(VenueMarketStatus.Delisted)
  }

  @Test
  fun `a market's increments and contract details are those of the host's market`() {
    for ((product, listed) in bybit.instruments) {
      for (instrument in listed) {
        val market = instrument.toVenueMarket(product) ?: continue
        assertThat(market.contractDetails).isEqualTo(instrument.contractDetails(product))
        assertThat(market.increments.price).isEqualTo(instrument.priceFilter.tickSize)
      }
    }
    // The size increment is the base precision for a spot market and the quantity step for a
    // contract.
    assertThat(market("BTC-USDT-SPOT").increments)
        .isEqualTo(MarketIncrements(BigDecimal("0.1"), BigDecimal("0.000001")))
    assertThat(market("BTC-USDT-PERP").increments)
        .isEqualTo(MarketIncrements(BigDecimal("0.1"), BigDecimal("0.001")))
    assertThat(market("BTC-USD-PERPINV").increments.size).isEqualTo(BigDecimal.ONE)
    assertThat(market("BTC-USDT-PERP").contractDetails.contractSizeAsset).isEqualTo("BTC")
    assertThat(market("BTC-USD-PERPINV").contractDetails.contractSizeAsset).isEqualTo("USD")
  }

  @Test
  fun `a perpetual says how it is funded, and no other market does`() {
    assertThat(market("BTC-USDT-PERP").fundingTerms)
        .isEqualTo(FundingTerms(8.hours, BigDecimal("0.005"), BigDecimal("-0.005")))
    assertThat(market("ETH-USDT-PERP").fundingTerms!!.interval).isEqualTo(4.hours)
    assertThat(market("BTC-USD-PERPINV").fundingTerms).isNotNull()
    assertThat(market("BTC-USDT-SPOT").fundingTerms).isNull()
    assertThat(market("BTC-USDT-FUT_20261225").fundingTerms).isNull()
    assertThat(market("BTC-USD-FUTINV_20261225").fundingTerms).isNull()
  }

  @Test
  fun `a market's stream group is its product, and none has a most in markets`() {
    assertThat(BYBIT_STREAM_GROUPS.map { it.id to it.maxMarketsPerStream })
        .containsExactly("spot" to null, "linear" to null, "inverse" to null)
    assertThat(market("BTC-USDT-SPOT").streamGroup).isEqualTo("spot")
    assertThat(market("BTC-USDT-PERP").streamGroup).isEqualTo("linear")
    assertThat(market("BTC-USDT-FUT_20261225").streamGroup).isEqualTo("linear")
    assertThat(market("BTC-USD-PERPINV").streamGroup).isEqualTo("inverse")
    assertThat(market("BTC-USD-FUTINV_20261225").streamGroup).isEqualTo("inverse")
  }

  @Test
  fun `a spot market has its book, its trades, its traded price, statistics and candles`() {
    val data = market("BTC-USDT-SPOT").data

    assertThat(data.orderBookL2!!.getDepth).isEqualTo(200)
    assertThat(data.orderBookL2!!.subscribeDepth).isEqualTo(50)
    assertThat(data.orderBookL1!!.subscribeSource).isEqualTo(DataSource.NATIVE)
    assertThat(data.trades!!.supportsTakerSide).isEqualTo(true)
    assertThat(data.trades!!.supportsTradeId).isEqualTo(true)
    assertThat(data.prices!!.traded).isNotNull()
    assertThat(data.prices!!.mark).isNull()
    assertThat(data.prices!!.index).isNull()
    assertThat(data.statistics!!.window).isEqualTo(BYBIT_STATISTICS_WINDOW)
    assertThat(data.statistics!!.supportedFields)
        .containsExactly(
            StatisticsField.OPEN,
            StatisticsField.HIGH,
            StatisticsField.LOW,
            StatisticsField.VOLUME_BASE,
            StatisticsField.VOLUME_QUOTE,
        )
    assertThat(data.candles!!.traded!!.supportedSubscribeIntervals)
        .isEqualTo(CandleInterval.entries.toList())
    assertThat(data.candles!!.traded!!.listByInstrumentBefore.defaultOrdering)
        .isEqualTo(CursorResultOrdering.REVERSE_CHRONOLOGICAL)
    assertThat(data.candles!!.mark).isNull()
    assertThat(data.candles!!.index).isNull()
    assertThat(data.indicativeFunding).isNull()
    assertThat(data.openInterest).isNull()
    assertThat(data.fundingPeriods).isNull()
  }

  @Test
  fun `a perpetual has the mark, the index, funding and open interest as well`() {
    for (name in listOf("BTC-USDT-PERP", "BTC-USD-PERPINV", "NEW-USDT-PERP")) {
      val data = market(name).data

      assertThat(data.orderBookL2).isEqualTo(market("BTC-USDT-SPOT").data.orderBookL2)
      assertThat(data.trades).isEqualTo(market("BTC-USDT-SPOT").data.trades)
      assertThat(data.prices!!.mark!!.subscribeSource).isEqualTo(DataSource.NATIVE)
      assertThat(data.prices!!.index!!.subscribeSource).isEqualTo(DataSource.NATIVE)
      assertThat(data.indicativeFunding!!.subscribeSource).isEqualTo(DataSource.NATIVE)
      assertThat(data.openInterest!!.unit).isEqualTo(OpenInterestUnit.CONTRACTS)
      assertThat(data.fundingPeriods!!.listByInstrument.supported).isEqualTo(true)
      // Bybit lists candles of the mark and index price, but does not push them.
      for (series in listOf(data.candles!!.mark!!, data.candles!!.index!!)) {
        assertThat(series.listByInstrument.supported).isEqualTo(true)
        assertThat(series.subscribeSource).isNull()
        assertThat(series.supportedSubscribeIntervals).isEqualTo(emptyList())
      }
      assertThat(data.candles!!.traded!!.subscribeSource).isEqualTo(DataSource.NATIVE)
    }
  }

  @Test
  fun `a dated future has what a perpetual has but funding and candles of its index`() {
    for (name in listOf("BTC-USDT-FUT_20261225", "BTC-USD-FUTINV_20261225")) {
      val data = market(name).data

      assertThat(data.orderBookL2).isNotNull()
      assertThat(data.orderBookL1).isNotNull()
      assertThat(data.trades).isNotNull()
      assertThat(data.prices!!.mark).isNotNull()
      assertThat(data.prices!!.index).isNotNull()
      assertThat(data.statistics).isNotNull()
      assertThat(data.openInterest).isNotNull()
      assertThat(data.candles!!.traded).isNotNull()
      assertThat(data.candles!!.mark).isNotNull()
      assertThat(data.candles!!.index).isNull()
      assertThat(data.indicativeFunding).isNull()
      assertThat(data.fundingPeriods).isNull()
    }
  }

  @Test
  fun `a market Bybit has closed has only the rates it was funded at`() {
    assertThat(market("OLD-USDT-PERP").data)
        .isEqualTo(VenueMarketData(fundingPeriods = market("BTC-USDT-PERP").data.fundingPeriods))
    assertThat(bybitMarketData(InstrumentType.FUTURE, served = false)).isEqualTo(VenueMarketData())
    assertThat(bybitMarketData(InstrumentType.SPOT, served = false)).isEqualTo(VenueMarketData())
  }

  @Test
  fun `everything a market has is Bybit's own`() {
    assertThat(markets.map { it.data }.toString().contains("EMULATED")).isEqualTo(false)
    assertThat(markets.map { it.data }.toString()).contains("NATIVE")
  }

  @Test
  fun `the lists are asked for three at a time at most, which leaves an order a request to go by`() {
    var going = 0
    var most = 0
    val slow =
        object : BybitV5MarketDataApi by bybit {
          override suspend fun getInstruments(category: BybitProductType, status: String?) =
              try {
                most = maxOf(most, ++going)
                delay(10.milliseconds)
                bybit.getInstruments(category, status)
              } finally {
                going--
              }
        }

    runBlocking { BybitVenueMarkets(slow).load() }

    assertThat(most).isEqualTo(3)
  }
}
