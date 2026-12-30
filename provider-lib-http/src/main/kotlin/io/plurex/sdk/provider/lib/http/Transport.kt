package io.plurex.sdk.provider.lib.http

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [send], which sends a request to [exchange] and gets its response. If that fails, it turns
 * the failure into one of the model's errors:
 * - [ErrorCodes.UNAVAILABLE] if the exchange could not be reached: no connection was made, one was
 *   not made in time, or the connection was lost before a response came.
 * - [ErrorCodes.UPSTREAM_TIMEOUT] if a connection was made and no response came in time.
 *
 * [ErrorCodes.UPSTREAM_FAILURE] is not raised here: it is for an exchange that answered with
 * something that cannot be used, which whoever reads the response says. After either error of this
 * function, it is not known whether the exchange acted on the request, except that it did not where
 * no connection was made.
 */
inline fun <T> upstream(exchange: String, send: () -> T): T =
    try {
      send()
    } catch (e: HttpRequestTimeoutException) {
      throw notInTime(exchange, e)
    } catch (e: ConnectTimeoutException) {
      throw notReached(exchange, e)
    } catch (e: SocketTimeoutException) {
      throw notInTime(exchange, e)
    } catch (e: IOException) {
      throw notReached(exchange, e)
    }

@PublishedApi
internal fun notReached(exchange: String, cause: Throwable): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(ErrorCodes.UNAVAILABLE, "$exchange could not be reached"), cause)

@PublishedApi
internal fun notInTime(exchange: String, cause: Throwable): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(ErrorCodes.UPSTREAM_TIMEOUT, "$exchange did not answer in time"), cause)

/**
 * How long an exchange asks for before it is called again, in the seconds of the answer's
 * `Retry-After` header, or null when it does not say so.
 */
fun HttpResponse.retryAfter(): Duration? =
    headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.seconds
