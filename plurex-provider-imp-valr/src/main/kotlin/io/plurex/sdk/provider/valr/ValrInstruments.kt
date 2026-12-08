package io.plurex.sdk.provider.valr

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.provider.valr.client.valrError

/** The kinds of instrument VALR has a symbol for: [toValrSymbol] takes these and no other. */
internal val VALR_INSTRUMENT_TYPES = listOf(InstrumentType.SPOT, InstrumentType.PERP)

/** The instrument, once it is of a kind VALR has; any other is refused before VALR is called. */
internal fun Instrument.onValr(): Instrument =
    if (type in VALR_INSTRUMENT_TYPES) this
    else
        throw valrError(
            ErrorCodes.NOT_SUPPORTED, "The execution host for VALR has no $type markets")
