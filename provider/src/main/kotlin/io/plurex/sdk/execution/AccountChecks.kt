package io.plurex.sdk.execution

import java.math.BigDecimal

/*
 * What a host that calls an exchange itself checks before it reads or sets a market setting, lists
 * the transactions or opens a stream: that the host declares the call, that the market has the
 * setting, and that a value to set is one the market accepts. A call that fails here has sent
 * nothing to the exchange.
 */

/** Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not list transactions. */
fun HostCapabilities.requireListTransactions() {
  if (!listTransactions.supported) notSupported("listing transactions")
}

/** Throws with [ErrorCodes.NOT_SUPPORTED] when the host has no order stream. */
fun HostCapabilities.requireSubscribeToOrders() {
  if (!supportsSubscribeToOrders) notSupported("following the account's orders")
}

/** Throws with [ErrorCodes.NOT_SUPPORTED] when the host has no transaction stream. */
fun HostCapabilities.requireSubscribeToTransactions() {
  if (!supportsSubscribeToTransactions) notSupported("following the account's transactions")
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not read leverage, or [market] has no
 * leverage that can be read.
 */
fun HostCapabilities.requireGetMarketLeverage(market: Market) {
  if (!supportsGetMarketLeverage) notSupported("reading a market's leverage")
  if (market.settingSpecs.leverage?.supportsGet != true)
      notSupported("reading the leverage of ${market.instrument.name()}")
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not set leverage, or [market] has no
 * leverage that can be set, and with [ErrorCodes.VALIDATION_FAILED] when [leverage] is not one the
 * market accepts.
 */
fun HostCapabilities.requireSetMarketLeverage(market: Market, leverage: BigDecimal) {
  if (!supportsSetMarketLeverage) notSupported("setting a market's leverage")
  val spec = market.settingSpecs.leverage?.takeIf { it.setEffectScope != null }
  if (spec == null) notSupported("setting the leverage of ${market.instrument.name()}")
  if (!spec.accepts(leverage))
      invalid(
          "leverage",
          "${market.instrument.name()} does not accept leverage ${leverage.toPlainString()}: it accepts " +
              "${spec.min.toPlainString()} to ${spec.max.toPlainString()}, in steps of " +
              spec.step.toPlainString())
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not read the position mode, or [market]
 * has no position mode that can be read.
 */
fun HostCapabilities.requireGetMarketPositionMode(market: Market) {
  if (!supportsGetMarketPositionMode) notSupported("reading a market's position mode")
  if (market.settingSpecs.positionMode?.supportsGet != true)
      notSupported("reading the position mode of ${market.instrument.name()}")
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not set the position mode, or [market]
 * has no position mode that can be set, and with [ErrorCodes.VALIDATION_FAILED] when [mode] is not
 * one the market offers.
 */
fun HostCapabilities.requireSetMarketPositionMode(market: Market, mode: PositionMode) {
  if (!supportsSetMarketPositionMode) notSupported("setting a market's position mode")
  val spec = market.settingSpecs.positionMode?.takeIf { it.setEffectScope != null }
  if (spec == null) notSupported("setting the position mode of ${market.instrument.name()}")
  if (mode !in spec.supportedModes)
      invalid(
          "mode",
          "$mode is not offered in ${market.instrument.name()}; offered: ${spec.supportedModes}")
}

/**
 * Whether the market accepts [leverage]: it must be from [MarketLeverageSpec.min] to
 * [MarketLeverageSpec.max], both included, and equal to the minimum plus a whole multiple of
 * [MarketLeverageSpec.step].
 */
fun MarketLeverageSpec.accepts(leverage: BigDecimal): Boolean =
    leverage >= min &&
        leverage <= max &&
        // A step that is not above zero is no rule, and nothing can be a multiple of it.
        (step.signum() <= 0 || (leverage - min).remainder(step).signum() == 0)

private fun invalid(path: String, message: String): Nothing =
    throw ExecutionHostException(
        ExecutionError(
            code = ErrorCodes.VALIDATION_FAILED,
            message = message,
            issues = listOf(ExecutionError.Issue(path, message)),
        ))

private fun notSupported(what: String): Nothing =
    throw ExecutionHostException(
        ExecutionError(ErrorCodes.NOT_SUPPORTED, "The host does not support $what"))
