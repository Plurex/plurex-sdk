package io.plurex.sdk.provider.lib.http

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Runs [send], which sends a request to [exchange] and gets its response. If that fails, it turns
 * the failure into one of the kit's errors: [ErrorCodes.UPSTREAM_TIMEOUT] if no response came in
 * time, and [ErrorCodes.UPSTREAM_FAILURE] for any other failure. After either error, it is not
 * known whether the exchange acted on the request.
 */
inline fun <T> upstream(exchange: String, send: () -> T): T =
    try {
      send()
    } catch (e: HttpRequestTimeoutException) {
      throw notInTime(exchange, e)
    } catch (e: ConnectTimeoutException) {
      throw notInTime(exchange, e)
    } catch (e: SocketTimeoutException) {
      throw notInTime(exchange, e)
    } catch (e: IOException) {
      throw ExecutionHostException(
          ExecutionError(ErrorCodes.UPSTREAM_FAILURE, "$exchange could not be reached"), e)
    }

@PublishedApi
internal fun notInTime(exchange: String, cause: Throwable): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(ErrorCodes.UPSTREAM_TIMEOUT, "$exchange did not answer in time"), cause)
