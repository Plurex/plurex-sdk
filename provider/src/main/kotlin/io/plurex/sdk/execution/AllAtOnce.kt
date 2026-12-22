package io.plurex.sdk.execution

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * [read] of each of these, all at once, in their order. When one fails, the others are ended and
 * its failure is thrown.
 *
 * It is for the lists of an exchange's few products, which a gateway that starts waits for. An HTTP
 * client sends a handful of requests to one address at a time and queues the rest, orders among
 * them, so it is not for more than a few at the same address.
 */
suspend fun <T, R> Iterable<T>.allAtOnce(read: suspend (T) -> R): List<R> = coroutineScope {
  map { async { read(it) } }.awaitAll()
}
