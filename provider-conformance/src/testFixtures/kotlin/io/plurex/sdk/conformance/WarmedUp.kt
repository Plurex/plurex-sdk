package io.plurex.sdk.conformance

import io.plurex.sdk.execution.InstrumentCatalogue
import kotlinx.coroutines.runBlocking

/** This catalogue with its markets loaded, as a provider plugin has it before it is called. */
fun <C : InstrumentCatalogue<*>> C.warmedUp(): C = also { runBlocking { it.warmUp() } }
