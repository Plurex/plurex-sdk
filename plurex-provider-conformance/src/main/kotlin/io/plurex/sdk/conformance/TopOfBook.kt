package io.plurex.sdk.conformance

import io.plurex.sdk.execution.Instrument
import java.math.BigDecimal

/** The best bid and ask in a market. A side is null when nobody is quoting it. */
data class TopOfBook(val bid: BigDecimal?, val ask: BigDecimal?)

/**
 * The one thing the kit asks of whoever runs it. A check has to price an order so that it rests, or
 * so that it trades, and an execution host has no market data. Give it the market's top of book
 * from wherever you read prices.
 */
fun interface TopOfBookSource {
  suspend fun topOfBook(instrument: Instrument): TopOfBook
}
