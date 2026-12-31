package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.IDENTIFIER_MAX_LENGTH
import java.math.BigDecimal

private val TICKER = Regex("^[A-Z0-9]+$")

/**
 * Whether an exchange's name can be used unchanged as an identifier: only A to Z and 0 to 9, and
 * not longer than [IDENTIFIER_MAX_LENGTH].
 */
internal fun canBeIdentifier(name: String): Boolean =
    name.length <= IDENTIFIER_MAX_LENGTH && TICKER.matches(name)

/** A name that means [factor] units of the asset that an exchange calls [plain]. */
internal data class Multiple(val factor: BigDecimal, val plain: String)

private val NUMBER_BEFORE = Regex("^(\\d+)([A-Z][A-Z0-9]*)$")
private val NUMBER_AFTER = Regex("^([A-Z0-9]*[A-Z])(\\d+)$")

/** Whether [factor] is a number of units that an exchange quotes in: 10, 100, 1000 and so on. */
private fun isMultiple(factor: BigDecimal): Boolean =
    factor >= BigDecimal.TEN && factor.stripTrailingZeros().unscaledValue() == 1.toBigInteger()

/** What a letter after a number multiplies it by. */
private val UNITS: Map<Char, BigDecimal> =
    mapOf('K' to BigDecimal(1_000), 'M' to BigDecimal(1_000_000))

/**
 * Every way to read the name as a number followed by another name, as in `1000PEPE`, `1MBONK` and
 * `10000SATS`. The name after the number does not have to be a known one. A `K` or an `M` after the
 * number is read first as the start of the name, and then as a thousand or a million. So
 * `1000000MOG` is read as a million `MOG` first, and then as a million million `OG`.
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

/** Reads the name as another name followed by a number, as in `SHIB1000`. */
internal fun numberAfter(name: String): Multiple? =
    NUMBER_AFTER.matchEntire(name)?.let { match ->
      val (plain, digits) = match.destructured
      Multiple(BigDecimal(digits), plain).takeIf { isMultiple(it.factor) }
    }

/**
 * Reads the name as a multiple of a name that [isKnown], with the number before that name or,
 * failing that, after it. Null when neither fits.
 */
internal fun multipleOf(name: String, isKnown: (String) -> Boolean): Multiple? =
    (numbersBefore(name) + listOfNotNull(numberAfter(name))).firstOrNull { isKnown(it.plain) }

private val LEVERAGE_NUMBER = Regex("^.+\\d+[LS]$")

/**
 * Whether the name is that of a leveraged token. There are two forms. One is a name that [isKnown],
 * of two characters or more, followed by `UP`, `DOWN`, `BULL` or `BEAR`. The other is any name that
 * ends in a number and `L` or `S`, such as `BTC3L`. Many ordinary names end in one of the words,
 * such as `JUP` and `SYRUP`, so a word counts only after a known name. The number and letter are
 * enough on their own.
 */
internal fun isLeveraged(name: String, isKnown: (String) -> Boolean): Boolean =
    LEVERAGE_NUMBER.matches(name) ||
        RefreshSettings.LEVERAGED_WORDS.any { word ->
          name.endsWith(word) &&
              name.removeSuffix(word).let { asset -> asset.length >= 2 && isKnown(asset) }
        }
