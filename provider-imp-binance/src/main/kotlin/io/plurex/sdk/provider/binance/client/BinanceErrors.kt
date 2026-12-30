package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import kotlin.time.Duration
import kotlinx.serialization.Serializable

/** What Binance answers a request it refuses with, on every product. */
@Serializable data class BinanceErrorBody(val code: Int? = null, val msg: String? = null)

/**
 * A failure of the client, as the kit's error. [code] and [msg] are Binance's own, when Binance
 * answered with them.
 */
internal fun binanceError(
    errorCode: String,
    message: String,
    code: Int? = null,
    msg: String? = null,
    cause: Throwable? = null,
    retryAfter: Duration? = null,
    instruments: List<Instrument> = emptyList(),
): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(
            code = errorCode,
            message = message,
            nativeCode = code?.toString(),
            nativeDescription = msg,
            retryAfter = retryAfter,
            instruments = instruments),
        cause)

/**
 * What a refusal of Binance's means: by its own code where it gave one, and by the HTTP [status]
 * where it gave none. The codes are those of the error pages of spot and of both futures products,
 * which number the same faults alike.
 *
 * Binance answers 429 when an address has used its request weight, and 418 when it has gone on
 * asking and is banned for a while; both are [ErrorCodes.RATE_LIMITED], and [retryAfter] is how
 * long Binance said to wait.
 */
internal fun binanceRefusal(
    status: Int,
    code: Int?,
    msg: String?,
    retryAfter: Duration? = null,
): ExecutionHostException {
  val words = msg?.takeIf { it.isNotBlank() }
  fun error(errorCode: String) =
      binanceError(
          errorCode,
          words ?: "Binance answered with status $status",
          code,
          words,
          retryAfter = retryAfter.takeIf { errorCode == ErrorCodes.RATE_LIMITED })
  if (status == 429 || status == 418) {
    val banned =
        if (status == 418) "Binance has banned this IP address for sending too many requests"
        else null
    val wait = retryAfter?.let { "try again in ${it.inWholeSeconds} seconds" }
    val message =
        listOfNotNull(banned, words, wait).joinToString(": ").ifEmpty { "Too many requests" }
    return binanceError(ErrorCodes.RATE_LIMITED, message, code, words, retryAfter = retryAfter)
  }
  return when (code) {
    null ->
        error(
            when (status) {
              401 -> ErrorCodes.CREDENTIAL_REJECTED
              // The firewall in front of the API, which answers before Binance does.
              403 -> ErrorCodes.ACCESS_DENIED
              503 -> ErrorCodes.UNAVAILABLE
              504 -> ErrorCodes.UPSTREAM_TIMEOUT
              else -> ErrorCodes.UPSTREAM_FAILURE
            })
    -1003,
    -1015 -> error(ErrorCodes.RATE_LIMITED)
    -1001,
    -1008,
    -1016 -> error(ErrorCodes.UNAVAILABLE)
    -1007 -> error(ErrorCodes.UPSTREAM_TIMEOUT)
    // The request reached Binance outside the time it was signed for: nothing was done, and the
    // same request made again is a new one.
    -1021 -> error(ErrorCodes.UNAVAILABLE)
    -1000,
    -1006 -> error(ErrorCodes.UPSTREAM_FAILURE)
    // A key Binance cannot read, a signature the key's secret did not make, and a key it does not
    // know. -2015 is also a key without the permission and one called from an address it is not
    // bound to: Binance says all three in one code, and the first is the one it is read as.
    -1022,
    -2014,
    -2015 -> error(ErrorCodes.CREDENTIAL_REJECTED)
    -1002,
    -1011,
    -4087,
    -4088 -> error(ErrorCodes.ACCESS_DENIED)
    -2017,
    -2023,
    -4109 -> error(ErrorCodes.ACCOUNT_SUSPENDED)
    -2013,
    -2026 -> error(ErrorCodes.ORDER_NOT_FOUND)
    -4116 -> error(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID)
    -2018,
    -2019,
    -2024,
    -4050,
    -4051 -> error(ErrorCodes.INSUFFICIENT_FUNDS)
    // The matching engine's refusals, which it tells apart only in words.
    -1010,
    -2010,
    -2011 -> error(matchingEngineCode(code, words.orEmpty()))
    // A filter of the symbol the order broke, which spot says as a failure of the filter.
    -1013 ->
        error(if (words?.contains("Filter failure") == true) VALIDATION else ErrorCodes.REJECTED)
    -1111,
    -4028,
    -4164 -> error(VALIDATION)
    else ->
        when {
          // Binance failed or timed out while it handled the request, whatever its code: it may
          // have
          // happened.
          status == 408 -> error(ErrorCodes.UPSTREAM_TIMEOUT)
          status >= 500 -> error(ErrorCodes.UPSTREAM_FAILURE)
          // A parameter Binance could not read, or one it does not take: the request was wrong.
          code in -1199..-1100 -> error(ErrorCodes.INVALID_REQUEST)
          // What a futures order broke of its symbol's price and quantity rules.
          code in -4014..-4001 || code in -4024..-4016 || code == -4029 || code == -4030 ->
              error(VALIDATION)
          else -> error(ErrorCodes.REJECTED)
        }
  }
}

private const val VALIDATION = ErrorCodes.VALIDATION_FAILED

/**
 * What the matching engine refused an order or a cancel for, by the words Binance documents for it.
 * An order it cannot find to cancel is one it never had or one that has closed, which it does not
 * tell apart: [ErrorCodes.ORDER_NOT_FOUND] here, and whoever cancels reads the order to tell.
 */
private fun matchingEngineCode(code: Int, words: String): String =
    when {
      words.startsWith("Unknown order sent") || words.contains("Order does not exist") ->
          ErrorCodes.ORDER_NOT_FOUND
      words.startsWith("Duplicate order sent") -> ErrorCodes.DUPLICATE_CLIENT_ORDER_ID
      words.contains("insufficient balance", ignoreCase = true) -> ErrorCodes.INSUFFICIENT_FUNDS
      words.startsWith("This action is disabled on this account") ||
          words.startsWith("This account may not place or cancel orders") ->
          ErrorCodes.ACCOUNT_SUSPENDED
      words.startsWith("This symbol is not permitted for this account") ||
          words.startsWith("This symbol is restricted for this account") ||
          words.contains("trading is not enabled") -> ErrorCodes.ACCESS_DENIED
      code == -2011 -> ErrorCodes.ORDER_NOT_FOUND
      else -> ErrorCodes.REJECTED
    }
