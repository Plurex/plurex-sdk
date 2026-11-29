package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.Check
import io.plurex.sdk.conformance.CheckContext
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.ensure
import io.plurex.sdk.conformance.listEvery
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketPosition
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.Position

class WalletsCheck : Check("The wallets are listed", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val wallets = context.host.listEvery { context.host.listWallets(context.credential, it) }
    for (wallet in wallets) {
      ensure(wallet.asset.isNotBlank()) { "A wallet has no asset: $wallet" }
      ensure(wallet.available <= wallet.total || wallet.total.signum() < 0) {
        "A wallet has more available than it holds: $wallet"
      }
    }
    return "${wallets.size} wallets"
  }
}

class OpenPositionsCheck : Check("The open positions are listed", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val positions =
        context.host.listEvery { context.host.listOpenPositions(context.credential, it) }
    ensure(positions.map { it.instrument }.toSet().size == positions.size) {
      "A market has more than one position"
    }
    for (position in positions) {
      ensure(position.longSide != null || position.shortSide != null) {
        "An open position has neither side: $position"
      }
      wrong(position)?.let { ensure(false) { it } }
    }
    return "${positions.size} open positions"
  }
}

class MarginStatesCheck : Check("The margin states are listed", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val states = context.host.listEvery { context.host.listMarginStates(context.credential, it) }
    ensure(states.map { it.marginGroupId }.toSet().size == states.size) {
      "Two margin groups have one ID"
    }
    for (state in states) {
      ensure(state.valueAsset.isNotBlank()) { "A margin group has no value asset: $state" }
      ensure(state.initialMargin.signum() >= 0) { "A margin group's margin is negative: $state" }
    }
    return "${states.size} margin groups"
  }
}

class MarketStateCheck(private val market: Market) :
    Check("The account's state in ${market.instrument} is read", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val state = context.host.getMarketState(context.credential, market.instrument)
    ensure(state.instrument == market.instrument) {
      "Asked for ${market.instrument} and answered for ${state.instrument}"
    }
    when (state) {
      is MarketState.Spot -> {
        ensure(state.base.available.signum() >= 0 && state.quote.available.signum() >= 0) {
          "A spot balance is negative: $state"
        }
      }
      is MarketState.SpotMargin ->
          ensure(state.collateral.available <= state.collateral.total) {
            "More collateral is available than there is: $state"
          }
      is MarketState.Derivative -> {
        ensure(state.position.instrument == market.instrument) {
          "The position is in ${state.position.instrument}"
        }
        ensure((state.leverageSetting != null) == (market.settingSpecs.leverage != null)) {
          "A leverage setting is reported exactly when the market has leverage: $state"
        }
        wrong(state.position)?.let { ensure(false) { it } }
      }
    }
    return state::class.simpleName.orEmpty()
  }
}

/** What is wrong with a position, or null. */
private fun wrong(position: MarketPosition): String? {
  for (side in listOfNotNull(position.longSide, position.shortSide)) {
    if (side.size.signum() <= 0) return "A side that is reported has no size: $position"
  }
  val longAgainstMark = position.longSide?.liquidationAgainstMark()
  val shortAgainstMark = position.shortSide?.liquidationAgainstMark()
  if ((longAgainstMark != null && longAgainstMark >= 0) ||
      (shortAgainstMark != null && shortAgainstMark <= 0))
      return "A liquidation price is not on the losing side of the mark: $position"
  return null
}

private fun Position.liquidationAgainstMark(): Int? =
    liquidationPrice?.let { liquidation -> markPrice?.let { liquidation.compareTo(it) } }
