package io.plurex.sdk.provider.lib.ws

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.STREAM_SILENCE_LIMIT
import kotlin.time.Duration
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * One public stream of an exchange, over one socket, for reading a venue's market data. The socket
 * connects when the flow is collected and closes when collection stops. [protocol] subscribes to
 * the markets the stream was opened for, authenticates if the exchange requires it on a public
 * stream, and reads the frames; the stream delivers what it reads from them. [request] is added to
 * the connection request, for an exchange that authenticates the handshake.
 *
 * A ping is sent every [pingInterval], so that a live socket always gets frames back, however quiet
 * its markets are. A socket that receives no frame for [staleAfter] is treated as dead, because a
 * half open connection never fails on its own.
 *
 * The socket is read even while the collector is busy, so that a slow collector is not mistaken for
 * a quiet socket. Up to [buffer] items that were read are held for the collector. If the collector
 * falls further behind than that, the stream delivers what was held and then ends with
 * [ErrorCodes.SLOW_CONSUMER], so nothing is skipped in the middle of a stream.
 *
 * The stream never ends without an error, and it does not reconnect: whoever collects it opens a
 * new one. It ends with [ErrorCodes.UNAVAILABLE] when the socket cannot be opened, is closed, fails
 * or goes quiet, unless [protocol] finds another cause in why it could not be opened or why it was
 * closed. It also ends with whatever [protocol] throws, as when the exchange refuses a market.
 *
 * This client needs ktor's `WebSockets` plugin installed.
 */
fun <T> HttpClient.publicStream(
    url: String,
    protocol: StreamProtocol<T>,
    buffer: Int = BUFFER,
    pingInterval: Duration = PING_INTERVAL,
    staleAfter: Duration = STREAM_SILENCE_LIMIT,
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
                        "The stream was ended: its reader fell more than $buffer messages behind"))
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
