package io.plurex.sdk.conformance

import io.plurex.sdk.execution.*
import java.math.BigDecimal

/**
 * A state that a run puts the account in before its checks and undoes after them. [prepare] and
 * [restore] each return a description of what they did, and throw when they cannot do it. If a
 * fixture cannot be prepared, the run makes no checks.
 */
interface Fixture {
  val name: String

  suspend fun prepare(context: CheckContext): String

  suspend fun restore(context: CheckContext): String
}

/** The result of one fixture: what it did, or why it failed. */
data class FixtureRecord(val name: String, val outcome: String, val failure: Throwable? = null) {
  val failed: Boolean
    get() = failure != null
}

/**
 * Keeps the run's own orders and positions apart from anything else on the account. The run does
 * not start on an account that holds a position unless that is allowed. If only the run uses the
 * account, every open order is cancelled before and after the checks, and none may be left. On any
 * account, the positions after the run must be the same as before it. The run reports a position
 * that is left but does not close it, because that would be a trade nobody asked for.
 */
class CleanAccountFixture : Fixture {
  override val name = "A clean account"

  private var positionsBefore: Map<String, BigDecimal> = emptyMap()

  override suspend fun prepare(context: CheckContext): String {
    val positions =
        context.host.listEvery { context.host.listOpenPositions(context.credential, it) }
    if (positions.isNotEmpty() && !context.config.allowOpenPositions)
        error(
            "The account holds positions in ${positions.map { it.instrument }}. The " +
                "run starts on such an account only when allowOpenPositions is set")
    positionsBefore = sizes(positions)
    if (!context.config.exclusiveAccount) return "a shared account, whose orders are left alone"
    return "${cancelOpenOrders(context)} open orders were cancelled"
  }

  override suspend fun restore(context: CheckContext): String {
    val cancelled =
        if (context.config.exclusiveAccount) {
          val cancelled = cancelOpenOrders(context)
          val left = context.await<List<Order>?>({ it.isNullOrEmpty() }) { openOrders(context) }
          if (!left.isNullOrEmpty()) error("Orders are left open: ${left.map { it.id }}")
          "$cancelled orders left open were cancelled"
        } else "each check cancelled its own orders"
    val after =
        context.await({ it == positionsBefore }) {
          sizes(context.host.listEvery { context.host.listOpenPositions(context.credential, it) })
        }
    if (after != positionsBefore)
        error("The positions are not as they were: before $positionsBefore, after $after")
    return "$cancelled, and the positions are as they were"
  }

  private fun sizes(positions: List<MarketPosition>): Map<String, BigDecimal> =
      positions
          .flatMap { position ->
            listOfNotNull(
                position.longSide?.let { "${position.instrument.name()} long" to it.size },
                position.shortSide?.let { "${position.instrument.name()} short" to it.size })
          }
          .associate { (side, size) -> side to size.stripTrailingZeros() }

  /** The open orders that the host can list, or null when it cannot list any. */
  private suspend fun openOrders(context: CheckContext): List<Order>? {
    val host = context.host
    val listing = host.host.capabilities.listOpenOrders
    return when {
      listing.global.supported ->
          host.listEvery { host.listOpenOrders(context.credential, OrdersScope.Global, it) }
      listing.byInstrument.supported ->
          context.markets.flatMap { market ->
            val scope = OrdersScope.ByInstrument(market.instrument)
            host.listEvery { host.listOpenOrders(context.credential, scope, it) }
          }
      else -> null
    }
  }

  /**
   * Cancels every open order and returns how many there were. It cancels them all at once if the
   * host can, and one by one if not.
   */
  private suspend fun cancelOpenOrders(context: CheckContext): String {
    val host = context.host
    val open = openOrders(context)
    if (open != null && open.isEmpty()) return "0"
    if (host.host.capabilities.cancelAllOrders.supportsGlobal) {
      // If this fails, the orders are cancelled one by one below.
      runCatching { host.cancelAllOrders(context.credential, OrdersScope.Global) }
    }
    if (open == null) return "an unknown number of"
    val left = context.await<List<Order>?>({ it.isNullOrEmpty() }) { openOrders(context) }
    context.cancelLeft(left.orEmpty().map { it.id }.toMutableList())
    return "${open.size}"
  }
}

/**
 * Sets each market's leverage to the value in [leverage], which is what the run needs to fund its
 * smallest order there. Afterwards it puts back the leverage the account had.
 */
class TradingLeverageFixture(private val leverage: Map<Instrument, BigDecimal>) : Fixture {
  override val name = "Leverage that funds the minimum order"

  private val originals = linkedMapOf<Instrument, BigDecimal>()

  override suspend fun prepare(context: CheckContext): String {
    for ((instrument, target) in leverage) {
      val original = read(context, instrument)
      if (original.compareTo(target) == 0) continue
      originals[instrument] = original
      set(context, instrument, target)
    }
    return if (originals.isEmpty()) "no leverage needed changing"
    else originals.keys.joinToString { "$it at ${leverage.getValue(it).toPlainString()}" }
  }

  override suspend fun restore(context: CheckContext): String {
    val failures = mutableListOf<String>()
    for ((instrument, original) in originals.entries.reversed()) {
      try {
        if (read(context, instrument).compareTo(original) != 0) set(context, instrument, original)
      } catch (e: Exception) {
        failures += "$instrument to ${original.toPlainString()}: ${e.message}"
      }
    }
    if (failures.isNotEmpty()) error("Leverage was not put back: ${failures.joinToString()}")
    return if (originals.isEmpty()) "nothing to put back"
    else "put back ${originals.entries.joinToString { "${it.key} to ${it.value.toPlainString()}" }}"
  }

  private suspend fun read(context: CheckContext, instrument: Instrument): BigDecimal {
    val state = context.host.getMarketState(context.credential, instrument)
    val setting =
        when (state) {
          is MarketState.Derivative -> state.leverageSetting
          is MarketState.SpotMargin -> state.leverageSetting
          is MarketState.Spot -> null
        }
    return (setting as? MarketLeverageSetting.Enabled)?.leverage
        ?: error("The leverage of $instrument is reported as $setting")
  }

  private suspend fun set(context: CheckContext, instrument: Instrument, leverage: BigDecimal) {
    context.host.setMarketLeverage(context.credential, instrument, leverage)
    val shown = context.await({ it.compareTo(leverage) == 0 }) { read(context, instrument) }
    check(shown.compareTo(leverage) == 0) {
      "The leverage of $instrument was set to ${leverage.toPlainString()} and is then " +
          "reported as $shown"
    }
  }
}
