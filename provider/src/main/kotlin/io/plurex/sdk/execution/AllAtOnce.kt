package io.plurex.sdk.execution

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * [read] of each of these, all at once, in their order. When one fails, the others are ended and
 * its failure is thrown. It is for the few requests an exchange's list of markets is made of, which
 * a gateway that starts waits for.
 */
suspend fun <T, R> Iterable<T>.allAtOnce(read: suspend (T) -> R): List<R> = coroutineScope {
  map { async { read(it) } }.awaitAll()
}
