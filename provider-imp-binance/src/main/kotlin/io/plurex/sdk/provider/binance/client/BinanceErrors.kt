package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import kotlin.time.Duration
import kotlinx.serialization.Serializable

/** The body of the response when Binance refuses a request. It is the same for every product. */
@Serializable data class BinanceErrorBody(val code: Int? = null, val msg: String? = null)

/**
 * Builds the SDK's error for a failed call to Binance. [code] and [msg] are Binance's own, if it
 * sent them.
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
 * Converts a refusal from Binance to an SDK error. It uses Binance's own code if there is one, and
 * the HTTP [status] if not. The codes come from the error pages of spot and of both futures
 * products, which use the same numbers for the same errors.
 *
 * Binance answers 429 when an IP address has used up its request weight. It answers 418 when the
 * address keeps sending requests after that and is banned for a while. Both become
 * [ErrorCodes.RATE_LIMITED], and [retryAfter] is how long Binance said to wait.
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
              // This comes from the firewall in front of the API, before the request reaches
              // Binance.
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
    // The request arrived outside the time window it was signed for, so Binance did nothing. It is
    // safe to send again, because it is signed again with a new timestamp.
    -1021 -> error(ErrorCodes.UNAVAILABLE)
    -1000,
    -1006 -> error(ErrorCodes.UPSTREAM_FAILURE)
    // The key is malformed (-2014), the signature does not match the key's secret (-1022), or
    // Binance does not know the key (-2015). Binance also uses -2015 for a key that lacks the
    // permission and for a call from an IP address that the key does not allow. These cases cannot
    // be told apart, so all are reported as a rejected credential.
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
    // Refusals by the matching engine. Only the message text says which kind each one is.
    -1010,
    -2010,
    -2011 -> error(matchingEngineCode(code, words.orEmpty()))
    // The order failed one of the symbol's filters. On spot, the message says "Filter failure".
    -1013 ->
        error(if (words?.contains("Filter failure") == true) VALIDATION else ErrorCodes.REJECTED)
    -1111,
    -4028,
    -4164 -> error(VALIDATION)
    else ->
        when {
          // Binance failed or timed out while it handled the request, whatever its code. The
          // request may have taken effect.
          status == 408 -> error(ErrorCodes.UPSTREAM_TIMEOUT)
          status >= 500 -> error(ErrorCodes.UPSTREAM_FAILURE)
          // Binance could not read a parameter, or does not accept it, so the request was wrong.
          code in -1199..-1100 -> error(ErrorCodes.INVALID_REQUEST)
          // A futures order broke one of its symbol's price or quantity rules.
          code in -4014..-4001 || code in -4024..-4016 || code == -4029 || code == -4030 ->
              error(VALIDATION)
          else -> error(ErrorCodes.REJECTED)
        }
  }
}

private const val VALIDATION = ErrorCodes.VALIDATION_FAILED

/**
 * Finds why the matching engine refused an order or a cancel, from the message text that Binance
 * documents. When Binance cannot find an order to cancel, it does not say whether the order never
 * existed or has already closed. This returns [ErrorCodes.ORDER_NOT_FOUND] for both, and the code
 * that cancels then reads the order to find out which it is.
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
