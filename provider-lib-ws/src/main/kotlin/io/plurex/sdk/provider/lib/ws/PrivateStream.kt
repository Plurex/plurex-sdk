package io.plurex.sdk.provider.lib.ws

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.STREAM_SILENCE_LIMIT
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow

/**
 * How a provider plugin talks to an exchange's private stream. It is another name for
 * [StreamProtocol].
 */
typealias PrivateStreamProtocol<T> = StreamProtocol<T>

/**
 * One private stream of an exchange, over one socket. The socket connects when the flow is
 * collected and closes when collection stops. [protocol] authenticates, subscribes and reads the
 * frames, and the stream delivers what it reads from them. [request] is applied to the connection
 * request, for an exchange that authenticates the handshake.
 *
 * A ping is sent every [pingInterval], so that a live socket always gets frames back, however quiet
 * the account is. A socket that receives no frame for [staleAfter] is treated as dead, because a
 * half open connection never fails on its own.
 *
 * The stream never ends without an error, and it does not reconnect. To go on, the collector opens
 * a new one. The stream ends with [ErrorCodes.UNAVAILABLE] when the socket cannot be opened, is
 * closed, fails or goes quiet. If the socket could not be opened or was closed because the exchange
 * refused something, [protocol] can give a more exact error instead. The stream also ends with
 * whatever [protocol] throws.
 *
 * This client needs ktor's `WebSockets` plugin installed.
 */
fun <T> HttpClient.privateStream(
    url: String,
    protocol: PrivateStreamProtocol<T>,
    pingInterval: Duration = PING_INTERVAL,
    staleAfter: Duration = STREAM_SILENCE_LIMIT,
    request: HttpRequestBuilder.() -> Unit = {},
): Flow<T> = exchangeStream("private stream", url, protocol, pingInterval, staleAfter, request)
