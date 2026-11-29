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
 * Serves one call: what [serve] throws leaves as the contract says an error does, a gRPC status
 * with an `ErrorDetail`. A host's refusal is that refusal. Anything else is `UNEXPECTED_ERROR`, and
 * says nothing of what was thrown: that goes to [log], without its message, which could hold
 * anything.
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

/** What is logged of an unexpected failure: where it was thrown and what kind it is, no message. */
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
 * Reads a request that has passed the contract's rules into the model. What still cannot be read,
 * such as a date that is no day of the calendar, is `INVALID_REQUEST`.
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
