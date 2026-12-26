package io.plurex.sdk.execution

import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

private val ASSET_NAME = Regex("""[\p{Lu}\p{Lo}\p{Lm}\p{Nd}.]{1,32}""")

/** Letters by their kind that show as nothing: the fillers of Korean. */
private val UNSEEN = Regex("""[\u115F\u1160\u3164\uFFA0]""")

/**
 * Whether the contract can carry [name] as an asset's: 1 to 32 letters and digits of any script, in
 * capitals where the script has them, and full stops. It is the contract's rule `asset_name`, for a
 * provider to leave out a market that no instrument can name. The two can differ on a letter that a
 * newer version of Unicode added or changed, because each goes by its own tables.
 */
fun isAssetName(name: String): Boolean = ASSET_NAME.matches(name) && !UNSEEN.containsMatchIn(name)

/**
 * An instrument's name, in the form `BASE-QUOTE-TYPE`, such as `BTC-USDT-PERP` or
 * `BTC-USD-FUTINV_20261225`. A market search is matched against it, and a host can put it in an ID
 * of its own to show which market the ID belongs to. [instrumentNamed] reads it back.
 */
fun Instrument.name(): String = "$base-$quote-${typeName()}"

internal fun Instrument.typeName(): String =
    when (this) {
      is Instrument.Spot -> "SPOT"
      is Instrument.Perp -> "PERP"
      is Instrument.PerpInv -> "PERPINV"
      is Instrument.Future -> "FUT_${expiry.compact()}"
      is Instrument.FutureInv -> "FUTINV_${expiry.compact()}"
      is Instrument.Option ->
          "OPT_${expiry.compact()}_${strike.stripTrailingZeros().toPlainString()}_$right"
    }

/** The instrument whose [Instrument.name] is [name], or null when no instrument has that name. */
fun instrumentNamed(name: String): Instrument? {
  val parts = name.split("-")
  if (parts.size != 3 || parts.any { it.isEmpty() }) return null
  val (base, quote, type) = parts
  val rest = type.split("_")
  return try {
    when {
      type == "SPOT" -> Instrument.Spot(base, quote)
      type == "PERP" -> Instrument.Perp(base, quote)
      type == "PERPINV" -> Instrument.PerpInv(base, quote)
      rest.size == 2 && rest[0] == "FUT" -> Instrument.Future(base, quote, rest[1].expiry())
      rest.size == 2 && rest[0] == "FUTINV" -> Instrument.FutureInv(base, quote, rest[1].expiry())
      rest.size == 4 && rest[0] == "OPT" ->
          Instrument.Option(
              base,
              quote,
              rest[1].expiry(),
              BigDecimal(rest[2]).stripTrailingZeros(),
              OptionRight.valueOf(rest[3]))
      else -> null
    }
  } catch (e: DateTimeParseException) {
    null
  } catch (e: IllegalArgumentException) {
    null
  }
}

private fun LocalDate.compact() = format(DateTimeFormatter.BASIC_ISO_DATE)

private fun String.expiry() = LocalDate.parse(this, DateTimeFormatter.BASIC_ISO_DATE)
