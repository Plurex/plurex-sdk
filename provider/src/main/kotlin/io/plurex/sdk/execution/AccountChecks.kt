package io.plurex.sdk.execution

import java.math.BigDecimal

/*
 * Checks for a host that calls an exchange itself. The host makes them before it reads or sets a
 * market setting, lists the transactions or opens a stream. They check that the host declares the
 * call, that the market has the setting, and that the market accepts a value to set. When a check
 * fails, nothing has been sent to the exchange.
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
 * Throws with [ErrorCodes.INVALID_REQUEST] when the query names a wallet group that the host does
 * not declare.
 */
fun HostCapabilities.requireWalletGroups(query: WalletsQuery) {
  val unknown = query.groups.filter { it !in supportedWalletGroups }
  if (unknown.isNotEmpty())
      throw ExecutionHostException(
          ExecutionError(
              ErrorCodes.INVALID_REQUEST,
              "The host has no wallet group named ${unknown.joinToString()}. " +
                  if (supportedWalletGroups.isEmpty()) "Its wallets are not in groups"
                  else "Its groups are ${supportedWalletGroups.joinToString()}"))
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not read leverage, or when the leverage
 * of [market] cannot be read.
 */
fun HostCapabilities.requireGetMarketLeverage(market: Market) {
  if (!supportsGetMarketLeverage) notSupported("reading a market's leverage")
  if (market.settingSpecs.leverage?.supportsGet != true)
      notSupported("reading the leverage of ${market.instrument.name()}")
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not set leverage, or when the leverage
 * of [market] cannot be set. Throws with [ErrorCodes.VALIDATION_FAILED] when the market does not
 * accept [leverage].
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
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not read the position mode, or when the
 * position mode of [market] cannot be read.
 */
fun HostCapabilities.requireGetMarketPositionMode(market: Market) {
  if (!supportsGetMarketPositionMode) notSupported("reading a market's position mode")
  if (market.settingSpecs.positionMode?.supportsGet != true)
      notSupported("reading the position mode of ${market.instrument.name()}")
}

/**
 * Throws with [ErrorCodes.NOT_SUPPORTED] when the host does not set the position mode, or when the
 * position mode of [market] cannot be set. Throws with [ErrorCodes.VALIDATION_FAILED] when the
 * market does not offer [mode].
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
        // A step of zero or less sets no rule, because nothing can be a multiple of it.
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
