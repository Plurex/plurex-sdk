package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import java.math.BigDecimal

private fun MarketState.leverage(): MarketLeverageSetting? =
    when (this) {
      is MarketState.Derivative -> leverageSetting
      is MarketState.SpotMargin -> leverageSetting
      is MarketState.Spot -> null
    }

/**
 * The account's leverage in a market is read. Where the market lets it be set, it is set to another
 * value the market accepts, read back from the setting and from the account's state, and then put
 * back.
 */
class LeverageSettingCheck(private val market: Market) :
    Check("The leverage of ${market.instrument} is read and set", CheckScope.SETTINGS) {
  private var original: BigDecimal? = null

  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val instrument = market.instrument
    if (!host.host.readsLeverage(market))
        skip(
            SkipClass.NOT_DECLARED,
            "Neither the host nor $instrument declares that its leverage can be read")
    val initial = host.getMarketLeverage(context.credential, instrument)
    // Asked again, since a host can learn the market's own maximum from the account's call.
    val spec = host.getMarket(instrument).settingSpecs.leverage!!
    if (initial is MarketLeverageSetting.Enabled) {
      ensure(initial.leverage >= spec.min) {
        "The leverage is reported as ${initial.leverage}, which is below ${spec.min}"
      }
    }
    if (!host.host.setsLeverage(market))
        return "the leverage is $initial; $instrument declares no way to set it"
    val from =
        (initial as? MarketLeverageSetting.Enabled)?.leverage
            ?: return "the leverage is $initial, which the check could not put back, so it is " +
                "not set"
    // An exchange can lower a market's maximum under the leverage an account has in it.
    if (from > spec.max)
        return "the leverage is $from, above the market's maximum of ${spec.max}, so the check " +
            "could not put it back and does not set it"
    val target =
        when {
          from + spec.step <= spec.max && spec.accepts(from + spec.step) -> from + spec.step
          spec.min.compareTo(from) != 0 -> spec.min
          else -> return "the leverage is $initial, the only one $instrument accepts"
        }

    original = from
    val answered = host.setMarketLeverage(context.credential, instrument, target)
    ensure(sameLeverage(answered, MarketLeverageSetting.Enabled(target))) {
      "Set to $target and the host answered with $answered"
    }
    val read =
        context.await({ sameLeverage(it, answered) }) {
          host.getMarketLeverage(context.credential, instrument)
        }
    ensure(sameLeverage(read, answered)) { "Set to $target and it is then reported as $read" }
    val state =
        context.await({ it != null && sameLeverage(it, answered) }) {
          host.getMarketState(context.credential, instrument).leverage()
        }
    ensure(state != null && sameLeverage(state, answered)) {
      "Set to $target and the account's state in $instrument says $state"
    }
    return "from $from to $target and back"
  }

  override suspend fun rollback(context: CheckContext) {
    val back = original ?: return
    context.host.setMarketLeverage(context.credential, market.instrument, back)
  }
}

/**
 * A leverage above the market's maximum or below its minimum is refused with VALIDATION_FAILED, and
 * the leverage stays as it was. The value below the minimum is still above zero, so it is not a
 * request to turn leverage off; a call that sets leverage never does that.
 */
class LeverageOutOfRangeCheck(private val market: Market) :
    Check("A leverage ${market.instrument} does not accept is refused", CheckScope.SETTINGS) {
  private var original: BigDecimal? = null

  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val instrument = market.instrument
    if (!host.host.setsLeverage(market))
        skip(
            SkipClass.NOT_DECLARED,
            "Neither the host nor $instrument declares that its leverage can be set")
    // What to put back, should the host take what it says it does not.
    val before = host.getMarketState(context.credential, instrument).leverage()
    // Asked again, since a host can learn the market's own maximum from the account's call.
    val spec = host.getMarket(instrument).settingSpecs.leverage!!
    original = (before as? MarketLeverageSetting.Enabled)?.leverage
    val beyond = spec.max + spec.step.max(BigDecimal.ONE)
    expectValidationFailure("Setting a leverage of $beyond, above ${spec.max}", inOneField = true) {
      host.setMarketLeverage(context.credential, instrument, beyond)
    }
    val under = spec.min.divide(BigDecimal(2))
    if (under.signum() > 0) {
      expectValidationFailure(
          "Setting a leverage of $under, below ${spec.min}", inOneField = true) {
            host.setMarketLeverage(context.credential, instrument, under)
          }
    }
    val after = host.getMarketState(context.credential, instrument).leverage()
    ensure(before == null || (after != null && sameLeverage(after, before))) {
      "The leverage was $before, and after the refused attempts to set it, it is $after"
    }
    original = null
    return "$beyond and $under refused"
  }

  override suspend fun rollback(context: CheckContext) {
    val back = original ?: return
    context.host.setMarketLeverage(context.credential, market.instrument, back)
  }
}

/**
 * The account's position mode in a market is read. Where the market lets it be set, it is set to
 * each other mode the market offers, read back, and then put back.
 */
class PositionModeSettingCheck(private val market: Market) :
    Check("The position mode of ${market.instrument} is read and set", CheckScope.SETTINGS) {
  private var original: PositionMode? = null

  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val instrument = market.instrument
    if (!host.host.readsPositionMode(market))
        skip(
            SkipClass.NOT_DECLARED,
            "Neither the host nor $instrument declares that its position mode can be read")
    val spec = market.settingSpecs.positionMode!!
    val initial = host.getMarketPositionMode(context.credential, instrument)
    ensure(initial in spec.supportedModes) {
      "The position mode is reported as $initial, but $instrument offers ${spec.supportedModes}"
    }
    if (!host.host.setsPositionMode(market))
        return "the position mode is $initial; $instrument declares no way to set it"
    val others = spec.supportedModes.filter { it != initial }
    if (others.isEmpty()) return "the position mode is $initial, the only one $instrument offers"

    original = initial
    for (mode in others) {
      val answered = host.setMarketPositionMode(context.credential, instrument, mode)
      ensure(answered == mode) { "Set to $mode and the host answered with $answered" }
      val read =
          context.await({ it == mode }) {
            host.getMarketPositionMode(context.credential, instrument)
          }
      ensure(read == mode) { "Set to $mode and it is then reported as $read" }
    }
    return "from $initial to ${others.joinToString()} and back"
  }

  override suspend fun rollback(context: CheckContext) {
    val back = original ?: return
    context.host.setMarketPositionMode(context.credential, market.instrument, back)
  }
}

/** A position mode the market does not offer is refused with VALIDATION_FAILED. */
class UnofferedPositionModeCheck(private val market: Market) :
    Check("A position mode ${market.instrument} does not offer is refused", CheckScope.SETTINGS) {
  private var original: PositionMode? = null

  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val instrument = market.instrument
    if (!host.host.setsPositionMode(market))
        skip(
            SkipClass.NOT_DECLARED,
            "Neither the host nor $instrument declares that its position mode can be set")
    val offered = market.settingSpecs.positionMode!!.supportedModes
    val unoffered =
        PositionMode.entries.firstOrNull { it !in offered }
            ?: skip(
                SkipClass.NOTHING_TO_CHECK,
                "$instrument offers every position mode, so there is none to refuse")
    // What to put back, should the host take what it says it does not.
    if (host.host.readsPositionMode(market))
        original = host.getMarketPositionMode(context.credential, instrument)
    expectValidationFailure("Setting the position mode $unoffered", inOneField = true) {
      host.setMarketPositionMode(context.credential, instrument, unoffered)
    }
    original = null
    return "$unoffered refused"
  }

  override suspend fun rollback(context: CheckContext) {
    val back = original ?: return
    context.host.setMarketPositionMode(context.credential, market.instrument, back)
  }
}
