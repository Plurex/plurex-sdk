package io.plurex.sdk.assets.refresh

import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One market as an exchange lists it. [base], [quote] and [settlement] are the exchange's own names
 * for the assets, exactly as it sent them. [status] and [underlying] are also the exchange's own
 * words. [lastPrice] is the last traded price as a plain decimal. It is null when the exchange
 * gives no price or gives zero.
 */
@Serializable
data class ObservedMarket(
    /** The exchange's product that lists the market. */
    val product: String,
    val symbol: String,
    val base: String,
    val quote: String,
    /** Null when the exchange does not name a settlement asset. */
    val settlement: String?,
    /** One of [MarketKind]. */
    val kind: String,
    val status: String?,
    val lastPrice: String?,
    /**
     * The exchange's own word for what kind of thing the base is, such as a coin or a share. Null
     * when the exchange does not say.
     */
    val underlying: String?,
    /**
     * How far the price moved over the last 24 hours, as a fraction written as a plain decimal:
     * `-0.015` is a fall of one and a half percent. Null when the exchange gives no figure for the
     * last 24 hours.
     */
    val dayChange: String? = null,
)

/** The kind of a market, worked out from the exchange's word for its contract. */
object MarketKind {
  const val SPOT = "spot"
  const val PERPETUAL = "perpetual"
  const val FUTURE = "future"
  const val OPTION = "option"

  /** A contract whose type this module does not recognise. */
  const val OTHER = "other"
}

/**
 * Every market one provider's exchange listed at [observedAt], sorted by product and then by
 * symbol.
 */
@Serializable
data class Observation(
    val provider: String,
    /** In ISO-8601, to the second. */
    val observedAt: String,
    val markets: List<ObservedMarket>,
)

/** Creates the observation of [provider] at [at], with [markets] sorted as they are in the file. */
fun observation(provider: String, at: Instant, markets: List<ObservedMarket>): Observation =
    Observation(
        provider = provider,
        observedAt = Instant.fromEpochSeconds(at.epochSeconds).toString(),
        markets = markets.sortedWith(compareBy({ it.product }, { it.symbol })),
    )

private val OBSERVATION_JSON = Json {
  prettyPrint = true
  prettyPrintIndent = "  "
  explicitNulls = true
}

/**
 * The observation as JSON for its file, with one field on each line. A missing value is written as
 * null.
 */
fun Observation.toJson(): String = OBSERVATION_JSON.encodeToString(this) + "\n"

/**
 * Writes the observation to `<provider>.json` in [directory], and creates the directory if needed.
 */
fun Observation.writeTo(directory: Path): Path {
  Files.createDirectories(directory)
  return directory.resolve("$provider.json").also { Files.writeString(it, toJson()) }
}

/** A change as a plain decimal, with no exponent. */
internal fun BigDecimal?.dayChange(): String? = this?.stripTrailingZeros()?.toPlainString()

/**
 * A last price as a plain decimal, with no exponent and with the digits the exchange sent. Zero
 * becomes null, because an exchange sends zero for a market that has not traded.
 */
internal fun BigDecimal?.lastPrice(): String? = this?.takeIf { it.signum() != 0 }?.toPlainString()
