package io.plurex.sdk.provider.binance.host.settings

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Market
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceLeverageBrackets
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.host.orders.product
import io.plurex.sdk.provider.binance.host.orders.read
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The maximum leverage of each futures market. Binance tells it with the symbol's leverage
 * brackets, and only to a request signed by an account, so none is known until an account's call
 * brings a key. Until then a market keeps the maximum it was made with, which is the highest any
 * market of Binance's has.
 */
class BinanceLeverageMaximums(
    private val client: BinanceClientApi,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
  private val maximums = ConcurrentHashMap<Pair<BinanceProduct, String>, BigDecimal>()
  private val reading = BinanceProduct.entries.associateWith { Mutex() }
  private val readAt = ConcurrentHashMap<BinanceProduct, TimeMark>()
  private val failedAt = ConcurrentHashMap<BinanceProduct, TimeMark>()

  /**
   * Reads the maximum of every market of [product], unless they were read within the hour. Where
   * Binance does not answer, what was known stands: a leverage above a market's maximum is then
   * refused by Binance. It is asked again a minute later, so that calls do not each wait for an
   * answer that does not come. Being rate limited is thrown: the call it is read for would be too.
   */
  suspend fun read(credential: Credential.ApiKey, product: BinanceProduct) {
    if (product == BinanceProduct.spot) return
    reading.getValue(product).withLock {
      if (readAt[product]?.let { it.elapsedNow() < READ_AGAIN_AFTER } == true) return
      if (failedAt[product]?.let { it.elapsedNow() < TRY_AGAIN_AFTER } == true) return
      val brackets =
          try {
            client
                .signedGet(credential, product, bracketsPath(product))
                .read<List<BinanceLeverageBrackets>>()
          } catch (e: ExecutionHostException) {
            if (e.error.code == ErrorCodes.RATE_LIMITED) throw e
            // A key that is refused says nothing of what another account's would be told.
            if (e.error.code !in OF_THE_KEY) failedAt[product] = timeSource.markNow()
            return
          }
      for (symbol in brackets) {
        val most = symbol.brackets.mapNotNull { it.initialLeverage }.maxOrNull() ?: continue
        maximums[product to symbol.symbol] = most
      }
      readAt[product] = timeSource.markNow()
    }
  }

  /** [market] with its own maximum, where that is known. */
  fun declaredOn(market: Market): Market {
    val leverage = market.settingSpecs.leverage ?: return market
    val most = maximums[market.instrument.product() to market.symbol] ?: return market
    return market.copy(
        settingSpecs = market.settingSpecs.copy(leverage = leverage.copy(max = most)))
  }

  /** COIN-M's first version answers by pair, whose symbols can differ, and its second by symbol. */
  private fun bracketsPath(product: BinanceProduct): List<String> =
      listOf(if (product == BinanceProduct.coinm) "v2" else "v1", "leverageBracket")

  private companion object {
    val READ_AGAIN_AFTER = 1.hours
    val TRY_AGAIN_AFTER = 1.minutes
    val OF_THE_KEY = setOf(ErrorCodes.CREDENTIAL_REJECTED, ErrorCodes.ACCESS_DENIED)
  }
}
