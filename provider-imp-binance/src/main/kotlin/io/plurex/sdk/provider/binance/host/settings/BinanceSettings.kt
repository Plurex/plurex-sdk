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

/** The error code that Binance sends if the account is already in the requested position mode. */
private const val NO_NEED_TO_CHANGE_POSITION_SIDE = "-4059"

/**
 * Reads and sets an account's leverage in a futures market, and its position mode. USDⓈ-M and
 * COIN-M share one position mode. This class does not check that the market has the setting or
 * accepts the value, so the caller must check first.
 */
class BinanceSettings(private val client: BinanceClientApi) {

  /**
   * Reads the account's leverage in a symbol. USDⓈ-M returns it in the symbol's configuration.
   * COIN-M returns it with the position, which it lists even if the account holds none.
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

  /** Sets the leverage of the symbol, and returns the leverage that Binance then reports. */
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
   * Sets the position mode of every USDⓈ-M and COIN-M market, through the API that [market] trades
   * on. Binance returns an error if the account is already in that mode, which is treated as
   * success. Binance also refuses the change while the account has a position or an open order on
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
