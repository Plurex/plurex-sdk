package io.plurex.sdk.gateway

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.contract.toStatusException
import java.time.DateTimeException
import kotlin.coroutines.cancellation.CancellationException

internal fun refusal(code: String, message: String) =
    ExecutionHostException(ExecutionError(code, message))

/**
 * Serves one call. An exception that [serve] throws becomes an error in the contract's form, a gRPC
 * status with an `ErrorDetail`. A host's refusal is passed on as it is. Any other exception becomes
 * `UNEXPECTED_ERROR`, with none of its details. Its details go to [log], but without its message,
 * which could contain anything, even a secret.
 */
internal inline fun <T> serving(call: String, log: (String) -> Unit, serve: () -> T): T =
    try {
      serve()
    } catch (e: CancellationException) {
      throw e
    } catch (e: ExecutionHostException) {
      throw e.toStatusException()
    } catch (e: Throwable) {
      if (e is VirtualMachineError) throw e
      log(unexpected(call, e))
      throw ExecutionError(ErrorCodes.UNEXPECTED_ERROR, "Unexpected failure").toStatusException()
    }

/**
 * The text logged for an unexpected failure: the types of the exceptions and where they were
 * thrown, without their messages.
 */
private fun unexpected(call: String, thrown: Throwable): String = buildString {
  append("Unexpected failure in $call")
  var cause: Throwable? = thrown
  val seen = mutableSetOf<Throwable>()
  while (cause != null && seen.add(cause)) {
    append("\n  ${cause::class.java.name}")
    cause.stackTrace.take(STACK_FRAMES).forEach { append("\n    at $it") }
    cause = cause.cause
  }
}

private const val STACK_FRAMES = 12

/**
 * Converts a request that has passed the contract's rules into the model. If it still cannot be
 * read, for example because a date is not in the calendar, this throws with `INVALID_REQUEST`.
 */
internal inline fun <T> read(convert: () -> T): T =
    try {
      convert()
    } catch (e: IllegalArgumentException) {
      throw refusal(ErrorCodes.INVALID_REQUEST, "The request cannot be read")
    } catch (e: DateTimeException) {
      throw refusal(ErrorCodes.INVALID_REQUEST, "The request cannot be read")
    } catch (e: ArithmeticException) {
      throw refusal(ErrorCodes.INVALID_REQUEST, "The request cannot be read")
    }
