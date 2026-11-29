package io.plurex.sdk.provider.lib.http

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * What exchanging a request and its response with [exchange] can fail with, as the kit's error: no
 * answer in time is [ErrorCodes.UPSTREAM_TIMEOUT], and any other failure to exchange them is
 * [ErrorCodes.UPSTREAM_FAILURE]. Whether the exchange acted on a request that failed so is not
 * known.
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
