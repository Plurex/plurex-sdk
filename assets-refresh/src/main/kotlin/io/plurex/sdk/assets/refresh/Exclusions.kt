package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.IDENTIFIER_MAX_LENGTH
import java.math.BigDecimal

private val TICKER = Regex("^[A-Z0-9]+$")

/** Whether an exchange's name could be an identifier as it is: A to Z and 0 to 9, and no longer. */
internal fun canBeIdentifier(name: String): Boolean =
    name.length <= IDENTIFIER_MAX_LENGTH && TICKER.matches(name)

/** A name read as [factor] of the asset an exchange calls [plain]. */
internal data class Multiple(val factor: BigDecimal, val plain: String)

private val NUMBER_BEFORE = Regex("^(\\d+)([A-Z][A-Z0-9]*)$")
private val NUMBER_AFTER = Regex("^([A-Z0-9]*[A-Z])(\\d+)$")

/** A count an exchange quotes a unit in: 10, 100, 1000 and so on. */
private fun isMultiple(factor: BigDecimal): Boolean =
    factor >= BigDecimal.TEN && factor.stripTrailingZeros().unscaledValue() == 1.toBigInteger()

/** What a letter after a number multiplies it by. */
private val UNITS: Map<Char, BigDecimal> =
    mapOf('K' to BigDecimal(1_000), 'M' to BigDecimal(1_000_000))

/**
 * Every way the name reads as a number and then a name, as `1000PEPE`, `1MBONK` and `10000SATS` do,
 * whether or not what follows the number is a name anyone knows. A `K` or an `M` after the number
 * is read first as the start of the name and then as a thousand or a million: `1000000MOG` is a
 * million `MOG` before it is a million million `OG`.
 */
internal fun numbersBefore(name: String): List<Multiple> {
  val (digits, rest) = NUMBER_BEFORE.matchEntire(name)?.destructured ?: return emptyList()
  val number = BigDecimal(digits)
  val unit = UNITS[rest.first()]
  return listOfNotNull(
          Multiple(number, rest),
          unit?.takeIf { rest.length > 1 }?.let { Multiple(number * it, rest.drop(1)) },
      )
      .filter { isMultiple(it.factor) }
}

/** The name read with its number after it, as `SHIB1000` is. */
internal fun numberAfter(name: String): Multiple? =
    NUMBER_AFTER.matchEntire(name)?.let { match ->
      val (plain, digits) = match.destructured
      Multiple(BigDecimal(digits), plain).takeIf { isMultiple(it.factor) }
    }

/**
 * The name as a multiple of a name that [isKnown]: the number before it, or else after it. Null
 * where it is neither.
 */
internal fun multipleOf(name: String, isKnown: (String) -> Boolean): Multiple? =
    (numbersBefore(name) + listOfNotNull(numberAfter(name))).firstOrNull { isKnown(it.plain) }

private val LEVERAGE_NUMBER = Regex("^.+\\d+[LS]$")

/**
 * Whether the name is that of a leveraged token: a name that [isKnown], of two characters or more,
 * and then `UP`, `DOWN`, `BULL` or `BEAR`; or any name that ends in a number and `L` or `S`, as
 * `BTC3L` does. The words end many ordinary names, `JUP` and `SYRUP` among them, so they count only
 * after a known name. The number and letter are told by themselves.
 */
internal fun isLeveraged(name: String, isKnown: (String) -> Boolean): Boolean =
    LEVERAGE_NUMBER.matches(name) ||
        RefreshSettings.LEVERAGED_WORDS.any { word ->
          name.endsWith(word) &&
              name.removeSuffix(word).let { asset -> asset.length >= 2 && isKnown(asset) }
        }
