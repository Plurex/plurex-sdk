package io.plurex.sdk.execution

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Calls [read] for each item, all at the same time, and returns the results in the order of the
 * items. When one call fails, the others are cancelled and its failure is thrown.
 *
 * Use it to load the market lists of an exchange's few products, which a gateway waits for when it
 * starts. Do not use it for more than a few requests to the same address. An HTTP client sends only
 * a handful of requests to one address at a time and queues the rest, and orders would wait in that
 * queue too.
 */
suspend fun <T, R> Iterable<T>.allAtOnce(read: suspend (T) -> R): List<R> = coroutineScope {
  map { async { read(it) } }.awaitAll()
}
