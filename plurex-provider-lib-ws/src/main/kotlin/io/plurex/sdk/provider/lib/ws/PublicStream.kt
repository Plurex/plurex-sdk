package io.plurex.sdk.provider.lib.ws

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import kotlin.time.Duration
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * One public stream of an exchange, over one socket, as a venue's market data is read: connected
 * when it is collected, and closed when the collector goes. [protocol] subscribes the markets the
 * stream was opened for, authenticates where the exchange asks it of a public stream, and reads the
 * frames, and what it reads from them is what the stream delivers. [request] is added to the
 * connection request, for an exchange that authenticates the handshake.
 *
 * A ping goes out every [pingInterval], so that a live socket always has frames coming back however
 * quiet its markets are, and a socket with no frame for [staleAfter] is taken for dead: a
 * connection that is half open never fails on its own.
 *
 * The socket is read whatever its collector is doing, so that a slow collector is not taken for a
 * quiet socket, and up to [buffer] of what was read is held for it. A collector that falls further
 * behind than that ends the stream with [ErrorCodes.SLOW_CONSUMER], after what was held: nothing is
 * left out in the middle of a stream.
 *
 * The stream never ends without an error, and it does not connect again: whoever collects it opens
 * another. It ends with [ErrorCodes.UNAVAILABLE] when the socket cannot be opened, is closed, fails
 * or goes quiet, unless [protocol] reads something else in how it was not opened or was closed, and
 * with whatever [protocol] throws, as when the exchange refuses a market.
 *
 * This client needs ktor's `WebSockets` plugin installed.
 */
fun <T> HttpClient.publicStream(
    url: String,
    protocol: StreamProtocol<T>,
    buffer: Int = BUFFER,
    pingInterval: Duration = PING_INTERVAL,
    staleAfter: Duration = STALE_AFTER,
    request: HttpRequestBuilder.() -> Unit = {},
): Flow<T> =
    exchangeStream("public stream", url, protocol, pingInterval, staleAfter, request)
        .endingWhenBehind(buffer)

/**
 * This flow, collected whatever its own collector is doing, with up to [buffer] items held for that
 * collector. When one more arrives than can be held, and the collector still takes none once it has
 * been given its turn, the flow ends with [ErrorCodes.SLOW_CONSUMER]. However it ends, what was
 * held is delivered first.
 */
internal fun <T> Flow<T>.endingWhenBehind(buffer: Int): Flow<T> {
  require(buffer > 0) { "A stream holds at least one item for its collector" }
  return flow {
    coroutineScope {
      val held = Channel<T>(buffer)
      launch {
        try {
          collect {
            if (held.trySend(it).isFailure) {
              // A burst that was read without a pause can fill the buffer before the collector
              // has had a turn on the thread they share: it is given one before it is behind.
              yield()
              if (held.trySend(it).isFailure) {
                throw ExecutionHostException(
                    ExecutionError(
                        ErrorCodes.SLOW_CONSUMER,
                        "The stream's reader fell more than $buffer messages behind"))
              }
            }
          }
          held.close()
        } catch (e: Throwable) {
          // The collector is told, in its turn: a failure here is the stream's end, not a crash.
          held.close(e)
        }
      }
      for (item in held) emit(item)
    }
  }
}

private const val BUFFER = 1024
