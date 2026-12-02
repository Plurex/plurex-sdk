package io.plurex.sdk.provider.lib.ws

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.plurex.sdk.execution.ErrorCodes
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow

/** An exchange's private stream as its provider speaks it. It is a [StreamProtocol]. */
typealias PrivateStreamProtocol<T> = StreamProtocol<T>

/**
 * One private stream of an exchange, over one socket: connected when it is collected, and closed
 * when the collector goes. [protocol] authenticates, subscribes and reads the frames, and what it
 * reads from them is what the stream delivers. [request] is added to the connection request, for an
 * exchange that authenticates the handshake.
 *
 * A ping goes out every [pingInterval], so that a live socket always has frames coming back
 * whatever the account does, and a socket with no frame for [staleAfter] is taken for dead: a
 * connection that is half open never fails on its own.
 *
 * The stream never ends without an error, and it does not connect again: whoever collects it opens
 * another. It ends with [ErrorCodes.UNAVAILABLE] when the socket cannot be opened, is closed, fails
 * or goes quiet, unless [protocol] reads a refusal in how it was not opened or was closed, and with
 * whatever [protocol] throws.
 *
 * This client needs ktor's `WebSockets` plugin installed.
 */
fun <T> HttpClient.privateStream(
    url: String,
    protocol: PrivateStreamProtocol<T>,
    pingInterval: Duration = PING_INTERVAL,
    staleAfter: Duration = STALE_AFTER,
    request: HttpRequestBuilder.() -> Unit = {},
): Flow<T> = exchangeStream("private stream", url, protocol, pingInterval, staleAfter, request)
