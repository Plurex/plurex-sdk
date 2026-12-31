package io.plurex.sdk.provider.bybit.host.settings

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.name
import io.plurex.sdk.provider.bybit.client.BybitLeverageSet
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.BybitV5MarginMode
import io.plurex.sdk.provider.bybit.client.BybitV5Position
import io.plurex.sdk.provider.bybit.client.PositionModeSet
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.host.orders.category
import io.plurex.sdk.provider.bybit.toBybitSymbol
import java.math.BigDecimal

/**
 * An account's leverage and position mode in one of Bybit's contract markets. The caller must first
 * check that the market has the setting and accepts the value. This class does not check either.
 */
class BybitSettings(private val client: BybitV5ClientApi) {

  suspend fun leverage(
      credential: Credential.ApiKey,
      instrument: Instrument
  ): MarketLeverageSetting {
    val marginMode = client.getAccountInfo(credential).marginMode
    return client
        .getPositions(credential, instrument.category(), symbol = instrument.toBybitSymbol())
        .leverageSetting(marginMode)
  }

  /**
   * Sets the leverage of both sides of the market's position to [leverage]. Bybit's answer is
   * empty, so this returns the value that Bybit accepted. On a portfolio margin account Bybit
   * refuses the change (110038), and that error is passed on. The leverage of such an account reads
   * as disabled.
   */
  suspend fun setLeverage(
      credential: Credential.ApiKey,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting {
    client.setLeverage(
        credential,
        BybitLeverageSet(
            category = instrument.category(),
            symbol = instrument.toBybitSymbol(),
            buyLeverage = leverage.toPlainString(),
            sellLeverage = leverage.toPlainString()))
    return MarketLeverageSetting.Enabled(leverage)
  }

  /**
   * Reads the position mode from Bybit's position numbers: 0 is a one-way position, and 1 and 2 are
   * the two sides of a hedged one. Bybit lists a market's position even if none is held. If it
   * lists none, the mode is the only one that the market [offers]. If the market offers several,
   * the mode is unknown and this throws.
   */
  suspend fun positionMode(
      credential: Credential.ApiKey,
      instrument: Instrument,
      offers: List<PositionMode>,
  ): PositionMode {
    val positions =
        client.getPositions(credential, instrument.category(), symbol = instrument.toBybitSymbol())
    val positionIdx =
        positions.firstOrNull()?.positionIdx
            ?: return offers.singleOrNull()
                ?: throw bybitError(
                    ErrorCodes.UPSTREAM_FAILURE,
                    "Bybit listed no position for ${instrument.name()}, so its position mode is not known")
    return if (positionIdx == 0) PositionMode.NETTING else PositionMode.HEDGING
  }

  /** Bybit's answer is empty, so this returns the mode that Bybit accepted. */
  suspend fun setPositionMode(
      credential: Credential.ApiKey,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode {
    client.setPositionMode(
        credential,
        PositionModeSet(
            category = instrument.category(),
            symbol = instrument.toBybitSymbol(),
            mode =
                when (mode) {
                  PositionMode.NETTING -> MERGED_SINGLE
                  PositionMode.HEDGING -> BOTH_SIDES
                }))
    return mode
  }
}

/** Bybit's numbers for the two position modes. */
private const val MERGED_SINGLE = 0
private const val BOTH_SIDES = 3

/**
 * A market's leverage, for both the leverage query and the market state. It is disabled on a
 * portfolio margin account, where Bybit refuses leverage (110038), even if the positions still
 * carry a value.
 */
internal fun List<BybitV5Position>.leverageSetting(
    marginMode: BybitV5MarginMode
): MarketLeverageSetting {
  if (marginMode == BybitV5MarginMode.PORTFOLIO_MARGIN) return MarketLeverageSetting.Disabled
  val leverage = firstOrNull()?.leverage
  return if (leverage != null && leverage > BigDecimal.ZERO) {
    MarketLeverageSetting.Enabled(leverage)
  } else {
    MarketLeverageSetting.Unknown()
  }
}
