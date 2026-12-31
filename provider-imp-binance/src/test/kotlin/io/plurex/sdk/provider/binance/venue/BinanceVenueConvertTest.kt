package io.plurex.sdk.provider.binance.venue

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.provider.binance.client.BinanceClient
import io.plurex.sdk.provider.binance.client.BinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceKlineSeries
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.decoded
import io.plurex.sdk.provider.binance.isNumber
import io.plurex.sdk.provider.binance.recorded
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Checks how Binance's market data is converted to the venue's model. Each test reads a response
 * recorded from Binance's production API through the client, and most also check the request.
 */
class BinanceVenueConvertTest {
  private val now = Instant.parse("2026-12-03T00:00:00Z")
  private val asked = mutableListOf<String>()
  private var answer = ""
  private val client =
      BinanceClient(
          httpClient =
              HttpClient(
                  MockEngine { request ->
                    asked += request.url.toString().substringAfter(".com")
                    respond(answer)
                  }) {
                    expectSuccess = false
                  })

  private fun <T> read(recording: String, call: suspend BinanceClient.() -> T): T {
    answer = recorded(recording)
    return runBlocking { client.call() }
  }

  private fun market(product: BinanceProduct, name: String): VenueMarket =
      decoded<BinanceExchangeInfo>("${product.name}-exchangeInfo.json")
          .symbols
          .mapNotNull { it.toVenueMarket(product, null, now) }
          .single { it.instrument.name() == name }

  @Test
  fun `a futures symbol's mark, index and indicated funding are one read`() {
    val linear = read("live-f-premium.json") { getPremiumIndex(BinanceProduct.usdm, "BTCUSDT") }!!
    // COIN-M returns a list even for a single symbol.
    val inverse =
        read("live-d-premium.json") { getPremiumIndex(BinanceProduct.coinm, "BTCUSD_PERP") }!!

    assertThat(asked)
        .containsExactly(
            "/fapi/v1/premiumIndex?symbol=BTCUSDT", "/dapi/v1/premiumIndex?symbol=BTCUSD_PERP")
    assertThat(linear.toPrice(PriceKind.MARK, now).price).isNumber("56164.9978913")
    assertThat(linear.toPrice(PriceKind.INDEX, now).price).isNumber("56177.48108696")
    assertThat(linear.toPrice(PriceKind.MARK, now).observedAt)
        .isEqualTo(Instant.fromEpochMilliseconds(1796287451000))
    val funding = linear.toIndicativeFunding(now)
    assertThat(funding.rate).isNumber("-0.00000473")
    assertThat(funding.nextFundingTime).isEqualTo(Instant.fromEpochMilliseconds(1796313600000))
    assertThat(inverse.toPrice(PriceKind.MARK, now).price).isNumber("56098.09551993")
  }

  @Test
  fun `open interest is in contracts`() {
    val linear = read("live-f-oi.json") { getOpenInterest(BinanceProduct.usdm, "BTCUSDT") }
    val inverse = read("live-d-oi.json") { getOpenInterest(BinanceProduct.coinm, "BTCUSD_PERP") }

    assertThat(linear.toOpenInterest(now).amount).isNumber("115662.725")
    assertThat(linear.toOpenInterest(now).unit).isEqualTo(OpenInterestUnit.CONTRACTS)
    assertThat(inverse.toOpenInterest(now).amount).isNumber("10230047")
  }

  @Test
  fun `a day's statistics are in both assets, and an inverse contract's are told from its contracts`() {
    val spot = read("live-spot-ticker24.json") { getTicker(BinanceProduct.spot, "BTCUSDT") }!!
    val linear = read("live-f-ticker24.json") { getTicker(BinanceProduct.usdm, "BTCUSDT") }!!
    val inverse = read("live-d-ticker24.json") { getTicker(BinanceProduct.coinm, "BTCUSD_PERP") }!!

    val ofSpot = spot.toMarketStatistics(market(BinanceProduct.spot, "BTC-USDT-SPOT"), now)
    assertThat(ofSpot.window).isEqualTo(BINANCE_STATISTICS_WINDOW)
    assertThat(ofSpot.open).isNumber("60213.16")
    assertThat(ofSpot.high).isNumber("60248.36")
    assertThat(ofSpot.low).isNumber("55866")
    assertThat(ofSpot.previousClose).isNumber("60213.16")
    assertThat(ofSpot.volumeBase).isNumber("36443.30816")
    assertThat(ofSpot.volumeQuote).isNumber("2116814411.7527096")
    assertThat(spot.toTradedPrice(now).price).isNumber("56183.95")
    // The futures APIs do not send the close before the window.
    val ofLinear = linear.toMarketStatistics(market(BinanceProduct.usdm, "BTC-USDT-PERP"), now)
    assertThat(ofLinear.previousClose).isNull()
    assertThat(ofLinear.volumeBase).isNumber("317022.803")
    // 9,106,437 contracts of 100 USD, which equal 15,771.5 BTC.
    val ofInverse = inverse.toMarketStatistics(market(BinanceProduct.coinm, "BTC-USD-PERPINV"), now)
    assertThat(ofInverse.volumeBase).isNumber("15771.5")
    assertThat(ofInverse.volumeQuote).isNumber("910643700")
  }

  @Test
  fun `recent trades are oldest first, with the side that took`() {
    val spot = read("live-spot-trades.json") { getRecentTrades(BinanceProduct.spot, "BTCUSDT", 3) }
    // A futures API streams aggregate trades, so the reads use aggregate trades too.
    val linear =
        read("live-f-aggTrades.json") { getRecentTrades(BinanceProduct.usdm, "BTCUSDT", 3) }
    val inverse =
        read("live-d-aggTrades.json") { getRecentTrades(BinanceProduct.coinm, "BTCUSD_PERP", 3) }

    val first = spot.first().toTrade(now)
    assertThat(first.id).isEqualTo("6947607943")
    assertThat(first.price).isNumber("56188.44")
    assertThat(first.size).isNumber("0.0001")
    // The buyer was the maker, so the seller was the taker.
    assertThat(first.takerSide).isEqualTo(OrderSide.SELL)
    assertThat(first.observedAt).isEqualTo(Instant.fromEpochMilliseconds(1796287446273))
    assertThat(asked.drop(1))
        .containsExactly(
            "/fapi/v1/aggTrades?symbol=BTCUSDT&limit=3",
            "/dapi/v1/aggTrades?symbol=BTCUSD_PERP&limit=3")
    assertThat(linear.map { it.id }).containsExactly(3566054582, 3566054583, 3566054584)
    assertThat(linear.first().toTrade(now).takerSide).isEqualTo(OrderSide.BUY)
    assertThat(linear.first().toTrade(now).size).isNumber("0.234")
    // An inverse trade is sized in contracts.
    assertThat(inverse.first().toTrade(now).size).isNumber("3")
  }

  @Test
  fun `a candle of trades says what traded, and one of the mark price does not`() {
    val traded =
        read("live-spot-klines.json") {
          getKlines(BinanceKlineSeries.TRADED, BinanceProduct.spot, "BTCUSDT", "1m", 3)
        }
    val marked =
        read("live-f-mklines.json") {
          getKlines(BinanceKlineSeries.MARK, BinanceProduct.usdm, "BTCUSDT", "1m", 3)
        }

    assertThat(asked)
        .containsExactly(
            "/api/v3/klines?symbol=BTCUSDT&interval=1m&limit=3",
            "/fapi/v1/markPriceKlines?symbol=BTCUSDT&interval=1m&limit=3")
    val candle =
        traded
            .first()
            .toCandle(
                market(BinanceProduct.spot, "BTC-USDT-SPOT"),
                CandleInterval.MINUTE_1,
                BinanceKlineSeries.TRADED)
    assertThat(candle.startAt).isEqualTo(Instant.fromEpochMilliseconds(1796287320000))
    assertThat(candle.endAt).isEqualTo(Instant.fromEpochMilliseconds(1796287380000))
    assertThat(candle.open).isNumber("55973.31")
    assertThat(candle.high).isNumber("56121.58")
    assertThat(candle.low).isNumber("55973.31")
    assertThat(candle.close).isNumber("56112.71")
    assertThat(candle.volume?.asset).isEqualTo("BTC")
    assertThat(candle.volume?.value).isNumber("50.02489")
    assertThat(candle.turnover?.asset).isEqualTo("USDT")
    assertThat(candle.turnover?.value).isNumber("2803863.6103968")
    val mark =
        marked
            .first()
            .toCandle(
                market(BinanceProduct.usdm, "BTC-USDT-PERP"),
                CandleInterval.MINUTE_1,
                BinanceKlineSeries.MARK)
    assertThat(mark.close).isNumber("55939.3")
    assertThat(mark.volume).isNull()
    assertThat(mark.turnover).isEqualTo(null as AssetValue?)
  }

  @Test
  fun `a funding period is the rate Binance settled, at the mark it settled at`() {
    val periods =
        read("live-f-funding.json") { getFundingRates(BinanceProduct.usdm, "BTCUSDT", 3) }
            .map { it.toFundingPeriod() }

    assertThat(periods.first().fundingTime).isEqualTo(Instant.fromEpochMilliseconds(1796227200000))
    assertThat(periods.first().rate).isNumber("0.00007782")
    assertThat(periods.first().settlementPrice).isNumber("59673.59607246")
    assertThat(periods.first().settlementPriceKind).isEqualTo(PriceKind.MARK)
  }
}
