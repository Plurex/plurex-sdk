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
 * The maximum leverage of each futures market. Binance sends it with the symbol's leverage
 * brackets, and only in response to a signed request. No maximum is therefore known until an
 * account makes a call. Until then, a market keeps its initial maximum, which is the highest that
 * any Binance market has.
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
   * Reads the maximum leverage of every market of [product], unless it was read within the last
   * hour.
   *
   * If the read fails, the known values stay in place, and Binance itself refuses a leverage above
   * a market's maximum. The read is not tried again for a minute, so that calls do not each wait
   * for a response that does not come. A rate limit error is thrown, because the call that needed
   * this read would be rate limited too.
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
            // If this key is refused, another account's key may still work, so the failure is not
            // recorded.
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

  /** Returns [market] with its own maximum leverage, if that is known. */
  fun declaredOn(market: Market): Market {
    val leverage = market.settingSpecs.leverage ?: return market
    val most = maximums[market.instrument.product() to market.symbol] ?: return market
    return market.copy(
        settingSpecs = market.settingSpecs.copy(leverage = leverage.copy(max = most)))
  }

  /**
   * On COIN-M, version 1 returns the brackets by `pair`, but the symbols of one pair can have
   * different brackets. Version 2 returns them by symbol.
   */
  private fun bracketsPath(product: BinanceProduct): List<String> =
      listOf(if (product == BinanceProduct.coinm) "v2" else "v1", "leverageBracket")

  private companion object {
    val READ_AGAIN_AFTER = 1.hours
    val TRY_AGAIN_AFTER = 1.minutes
    val OF_THE_KEY = setOf(ErrorCodes.CREDENTIAL_REJECTED, ErrorCodes.ACCESS_DENIED)
  }
}
