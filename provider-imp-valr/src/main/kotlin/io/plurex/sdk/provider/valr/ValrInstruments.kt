package io.plurex.sdk.provider.valr

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.provider.valr.client.valrError

/** The kinds of instrument that VALR has. [toValrSymbol] accepts only these. */
internal val VALR_INSTRUMENT_TYPES = listOf(InstrumentType.SPOT, InstrumentType.PERP)

/** Returns this instrument if VALR has its kind. Any other is refused before VALR is called. */
internal fun Instrument.onValr(): Instrument =
    if (type in VALR_INSTRUMENT_TYPES) this
    else throw valrError(ErrorCodes.NOT_SUPPORTED, "The host valr has no $type markets")
