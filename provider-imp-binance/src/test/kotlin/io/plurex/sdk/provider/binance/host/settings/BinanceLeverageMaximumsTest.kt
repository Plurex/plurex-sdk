package io.plurex.sdk.provider.binance.host.settings

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.provider.binance.ACCOUNT
import io.plurex.sdk.provider.binance.BinanceExecutionHost
import io.plurex.sdk.provider.binance.FakeBinanceClient
import io.plurex.sdk.provider.binance.FakeBinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.refuse
import io.plurex.sdk.provider.binance.warmMarkets
import java.math.BigDecimal
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Tests the maximum leverage that a futures market declares, before and after an account makes a
 * call.
 */
class BinanceLeverageMaximumsTest {
  private val binance = FakeBinanceClient()
  private val markets = warmMarkets(FakeBinanceExchangeInfo())
  private val host = BinanceExecutionHost(binance, markets)
  private val perp = Instrument.Perp("BTC", "USDT")
  private val inverse = Instrument.PerpInv("BTC", "USD")

  @Test
  fun `a market declares its own maximum once an account has asked, and a leverage is held to it`() {
    brackets(BinanceProduct.usdm, "v1", "BTCUSDT", 40)
    set(BinanceProduct.usdm, "BTCUSDT", 40)

    runBlocking {
      assertThat(maximum(perp)).isEqualTo(BigDecimal(150))

      val refused =
          runCatching { host.setMarketLeverage(ACCOUNT, perp, BigDecimal(41)) }.exceptionOrNull()
      val taken = host.setMarketLeverage(ACCOUNT, perp, BigDecimal(40))

      assertThat((refused as ExecutionHostException).error.code)
          .isEqualTo(ErrorCodes.VALIDATION_FAILED)
      assertThat(taken).isEqualTo(MarketLeverageSetting.Enabled(BigDecimal(40)))
      assertThat(maximum(perp)).isEqualTo(BigDecimal(40))
      // The markets of the other API are unaffected, because their maximums have not been
      // requested.
      assertThat(maximum(inverse)).isEqualTo(BigDecimal(150))
    }
    assertThat(binance.asked.map { it.path }).containsExactly("v1/leverageBracket", "v1/leverage")
  }

  @Test
  fun `where Binance does not say the maximums, it is left to refuse a leverage itself`() {
    binance.on("GET", BinanceProduct.usdm, "v1/leverageBracket") {
      refuse(-1000, "An unknown error occurred")
    }
    set(BinanceProduct.usdm, "BTCUSDT", 41)

    val taken = runBlocking { host.setMarketLeverage(ACCOUNT, perp, BigDecimal(41)) }

    assertThat(taken).isEqualTo(MarketLeverageSetting.Enabled(BigDecimal(41)))
  }

  @Test
  fun `a read that failed is not made again for a minute, and being rate limited is thrown`() {
    val time = TestTimeSource()
    val maximums = BinanceLeverageMaximums(binance, time)
    fun answer(code: Int) =
        binance.on("GET", BinanceProduct.usdm, "v1/leverageBracket") { refuse(code, "No") }
    fun read() = runCatching { runBlocking { maximums.read(ACCOUNT, BinanceProduct.usdm) } }

    answer(-1000)
    repeat(3) { assertThat(read().isSuccess).isEqualTo(true) }
    assertThat(binance.asked.size).isEqualTo(1)

    time += 1.minutes
    answer(-1003)
    repeat(2) {
      assertThat((read().exceptionOrNull() as ExecutionHostException).error.code)
          .isEqualTo(ErrorCodes.RATE_LIMITED)
    }
    assertThat(binance.asked.size).isEqualTo(3)
  }

  @Test
  fun `COIN-M is asked by symbol, and again after an hour`() {
    val time = TestTimeSource()
    val maximums = BinanceLeverageMaximums(binance, time)
    brackets(BinanceProduct.coinm, "v2", "BTCUSD_PERP", 100)
    fun declared() = maximums.declaredOn(markets.get(inverse)).settingSpecs.leverage!!.max.toInt()

    runBlocking {
      maximums.read(ACCOUNT, BinanceProduct.coinm)
      brackets(BinanceProduct.coinm, "v2", "BTCUSD_PERP", 50)
      time += 59.minutes
      maximums.read(ACCOUNT, BinanceProduct.coinm)
      assertThat(declared()).isEqualTo(100)
      time += 1.minutes
      maximums.read(ACCOUNT, BinanceProduct.coinm)
      assertThat(declared()).isEqualTo(50)
    }
  }

  private suspend fun maximum(instrument: Instrument): BigDecimal =
      host.getMarket(instrument).settingSpecs.leverage!!.max

  private fun brackets(product: BinanceProduct, version: String, symbol: String, most: Int) =
      binance.on("GET", product, "$version/leverageBracket") {
        """[{"symbol":"$symbol","brackets":[{"bracket":1,"initialLeverage":$most},
          {"bracket":2,"initialLeverage":${most / 2}}]}]"""
      }

  private fun set(product: BinanceProduct, symbol: String, leverage: Int) =
      binance.on("POST", product, "v1/leverage") {
        """{"leverage":$leverage,"maxNotionalValue":"1000000","symbol":"$symbol"}"""
      }
}
