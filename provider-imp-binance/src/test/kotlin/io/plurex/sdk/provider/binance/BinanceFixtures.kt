package io.plurex.sdk.provider.binance

import assertk.Assert
import assertk.assertions.isEqualByComparingTo
import assertk.assertions.isNotNull
import io.plurex.sdk.provider.binance.client.BINANCE_JSON
import java.math.BigDecimal
import kotlinx.serialization.json.JsonElement

/** The recorded response in the file [name], taken from Binance's public API. */
internal fun recorded(name: String): String =
    checkNotNull(object {}.javaClass.getResource("/binance/$name")) { "No recording $name" }
        .readText()

internal inline fun <reified T> decoded(name: String): T =
    BINANCE_JSON.decodeFromString(recorded(name))

internal fun parsed(name: String): JsonElement = BINANCE_JSON.parseToJsonElement(recorded(name))

/** Checks that the number equals [written], ignoring its scale. */
internal fun Assert<BigDecimal?>.isNumber(written: String) =
    isNotNull().isEqualByComparingTo(BigDecimal(written))
