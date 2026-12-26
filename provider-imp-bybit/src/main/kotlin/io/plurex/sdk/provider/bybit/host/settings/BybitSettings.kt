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
 * An account's leverage and position mode in one of Bybit's contract markets. Whether a market has
 * the setting, and what it accepts for it, is for whoever calls to have checked against the market:
 * nothing here asks.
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
   * Sets the leverage of both sides of the market's position to [leverage]. Bybit answers a set
   * with nothing, so the answer is what it accepted. Bybit itself refuses the set of a portfolio
   * margined account (110038), whose leverage reads disabled, and that is the refusal passed on.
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
   * A one-way position is Bybit's position 0, and the two sides of a hedged one are 1 and 2. Bybit
   * lists a market's position whether or not one is held; should it list none, the mode is the one
   * mode the market [offers], and where the market offers more than one it is not known, which is
   * an answer that cannot be used.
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

  /** Bybit answers a set with nothing, so the answer is what it accepted. */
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

/** Bybit's own numbers for the two position modes. */
private const val MERGED_SINGLE = 0
private const val BOTH_SIDES = 3

/**
 * A market's leverage as the leverage query and the market state both report it. Bybit refuses
 * leverage on a portfolio margined account (110038), whatever its positions still carry.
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
