package io.plurex.sdk.provider.binance.host.settings

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceLeverage
import io.plurex.sdk.provider.binance.client.BinancePositionMode
import io.plurex.sdk.provider.binance.client.BinancePositionRisk
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSend
import io.plurex.sdk.provider.binance.client.BinanceSymbolConfig
import io.plurex.sdk.provider.binance.host.orders.path
import io.plurex.sdk.provider.binance.host.orders.product
import io.plurex.sdk.provider.binance.host.orders.read
import io.plurex.sdk.provider.binance.pairOf
import java.math.BigDecimal

/** What Binance answers a change of the position mode to the mode the account is in with. */
private const val NO_NEED_TO_CHANGE_POSITION_SIDE = "-4059"

/**
 * An account's leverage in a futures market of Binance's, and the position mode of its futures
 * account, which is one for USDⓈ-M and COIN-M together. Whether a market has the setting, and what
 * it accepts for it, is for whoever calls to have checked against the market: nothing here asks.
 */
class BinanceSettings(private val client: BinanceClientApi) {

  /**
   * USDⓈ-M says an account's leverage in a symbol with the symbol's configuration, and COIN-M with
   * the position, which it lists whether or not one is held.
   */
  suspend fun leverage(credential: Credential.ApiKey, market: Market): MarketLeverageSetting {
    val product = market.instrument.product()
    val leverage =
        if (product == BinanceProduct.usdm)
            client
                .signedGet(
                    credential,
                    product,
                    product.path("symbolConfig"),
                    listOf("symbol" to market.symbol))
                .read<List<BinanceSymbolConfig>>()
                .firstOrNull { it.symbol == market.symbol }
                ?.leverage
        else
            client
                .signedGet(
                    credential,
                    product,
                    product.path("positionRisk"),
                    listOf("pair" to pairOf(market.symbol)))
                .read<List<BinancePositionRisk>>()
                .firstOrNull { it.symbol == market.symbol }
                ?.leverage
    return if (leverage != null && leverage.signum() > 0) MarketLeverageSetting.Enabled(leverage)
    else MarketLeverageSetting.Unknown()
  }

  /** Sets the leverage of the symbol; the answer is the leverage Binance says it now has. */
  suspend fun setLeverage(
      credential: Credential.ApiKey,
      market: Market,
      leverage: BigDecimal,
  ): MarketLeverageSetting {
    val product = market.instrument.product()
    val set =
        client
            .signedSend(
                BinanceSend.POST,
                credential,
                product,
                product.path("leverage"),
                listOf(
                    "symbol" to market.symbol,
                    "leverage" to leverage.stripTrailingZeros().toPlainString()))
            .read<BinanceLeverage>()
    return MarketLeverageSetting.Enabled(set.leverage ?: leverage)
  }

  suspend fun positionMode(credential: Credential.ApiKey, market: Market): PositionMode {
    val product = market.instrument.product()
    val hedged =
        client
            .signedGet(credential, product, product.path("positionSide", "dual"))
            .read<BinancePositionMode>()
            .dualSidePosition
    return if (hedged) PositionMode.HEDGING else PositionMode.NETTING
  }

  /**
   * Sets the mode of every futures market, USDⓈ-M and COIN-M, through the API [market] trades on.
   * Binance refuses a change to the mode the account is already in, which is the mode asked for,
   * and so is no failure. It refuses one while the account has a position or an open order on
   * either API.
   */
  suspend fun setPositionMode(
      credential: Credential.ApiKey,
      market: Market,
      mode: PositionMode,
  ): PositionMode {
    val product = market.instrument.product()
    try {
      client.signedSend(
          BinanceSend.POST,
          credential,
          product,
          product.path("positionSide", "dual"),
          listOf("dualSidePosition" to (mode == PositionMode.HEDGING).toString()))
    } catch (e: ExecutionHostException) {
      if (e.error.nativeCode != NO_NEED_TO_CHANGE_POSITION_SIDE) throw e
    }
    return mode
  }
}
