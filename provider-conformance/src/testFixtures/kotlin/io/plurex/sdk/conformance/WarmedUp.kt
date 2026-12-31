package io.plurex.sdk.conformance

import io.plurex.sdk.execution.InstrumentCatalogue
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking

/** Loads this catalogue's markets, as a provider plugin does before it is called. */
fun <C : InstrumentCatalogue<*>> C.warmedUp(): C = also {
  runBlocking { it.refresh(Duration.INFINITE) }
}
