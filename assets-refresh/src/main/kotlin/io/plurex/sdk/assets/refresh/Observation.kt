package io.plurex.sdk.assets.refresh

import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One market as an exchange lists it. [base], [quote] and [settlement] are the exchange's own names
 * of the assets, exactly as it sent them, and [status] and [underlying] are its own words.
 * [lastPrice] is the price it last traded at, as a plain decimal, and null where the exchange has
 * none or says zero.
 */
@Serializable
data class ObservedMarket(
    /** The product of the exchange the market was listed in. */
    val product: String,
    val symbol: String,
    val base: String,
    val quote: String,
    /** Null where the exchange names no asset the market settles in. */
    val settlement: String?,
    /** One of [MarketKind]. */
    val kind: String,
    val status: String?,
    val lastPrice: String?,
    /**
     * The exchange's own word for what the market's base is, as a coin or a share is. Null where
     * the exchange says none.
     */
    val underlying: String?,
    /**
     * How far the price moved over the last 24 hours, as a fraction and a plain decimal: `-0.015`
     * is a fall of one and a half percent. Null where the exchange gives no figure that is of the
     * last 24 hours.
     */
    val dayChange: String? = null,
)

/** What a market is, from the exchange's word for its contract. */
object MarketKind {
  const val SPOT = "spot"
  const val PERPETUAL = "perpetual"
  const val FUTURE = "future"
  const val OPTION = "option"

  /** A contract whose word is none this step knows. */
  const val OTHER = "other"
}

/** Every market one provider's exchange listed at [observedAt], by product and then by symbol. */
@Serializable
data class Observation(
    val provider: String,
    /** In ISO-8601, to the second. */
    val observedAt: String,
    val markets: List<ObservedMarket>,
)

/** The observation of [provider] at [at], with [markets] put in the order a file has them in. */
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

/** The observation as its file holds it: one line a field, and a field with no value as null. */
fun Observation.toJson(): String = OBSERVATION_JSON.encodeToString(this) + "\n"

/** Writes the observation to `<provider>.json` in [directory], which is made if it is not there. */
fun Observation.writeTo(directory: Path): Path {
  Files.createDirectories(directory)
  return directory.resolve("$provider.json").also { Files.writeString(it, toJson()) }
}

/**
 * A last price as a plain decimal, with no exponent and the digits the exchange sent. A price of
 * zero is none: it is what an exchange sends of a market that has not traded.
 */
/** A change as a plain decimal, with no exponent. */
internal fun BigDecimal?.dayChange(): String? = this?.stripTrailingZeros()?.toPlainString()

internal fun BigDecimal?.lastPrice(): String? = this?.takeIf { it.signum() != 0 }?.toPlainString()
