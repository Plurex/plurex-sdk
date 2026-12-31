package io.plurex.sdk.execution

import kotlin.time.Duration

/**
 * Why a call was refused or failed. [code] is one of [ErrorCodes], and is what a program should act
 * on; [message] is for a person to read and can change.
 */
data class ExecutionError(
    val code: String,
    val message: String,
    /** The host's own code, when the host refused and gave one. */
    val nativeCode: String? = null,
    /** The host's own words, when the host refused and gave them. */
    val nativeDescription: String? = null,
    /** What is wrong, with one entry for each fault, when the code is one that lists faults. */
    val issues: List<Issue> = emptyList(),
    /**
     * How long the host asks the caller to wait before calling again, for
     * [ErrorCodes.RATE_LIMITED]. Null when the host does not say. A host can ban an address that
     * keeps calling.
     */
    val retryAfter: Duration? = null,
    /**
     * The instruments that made a venue refuse a stream. If the venue refused several together and
     * did not say which is at fault, all of them are listed. Empty for any other failure.
     */
    val instruments: List<Instrument> = emptyList(),
) {
  /** One fault. [path] is the field at fault, or null when the fault is not in a single field. */
  data class Issue(val path: String?, val message: String)
}

/** Thrown when a call is refused or fails. [error] says why. */
class ExecutionHostException(val error: ExecutionError, cause: Throwable? = null) :
    Exception("${error.code}: ${error.message}", cause)

/**
 * The codes an [ExecutionError] carries, as the contract lists them in `errors.proto`. A newer host
 * can send a code that is not here. Handle it as a failure with no known cause.
 */
object ErrorCodes {
  const val INVALID_REQUEST = "INVALID_REQUEST"
  const val VALIDATION_FAILED = "VALIDATION_FAILED"
  const val INVALID_CREDENTIAL = "INVALID_CREDENTIAL"
  const val NOT_SUPPORTED = "NOT_SUPPORTED"
  const val CREDENTIAL_REJECTED = "CREDENTIAL_REJECTED"
  const val ACCESS_DENIED = "ACCESS_DENIED"
  const val ACCOUNT_SUSPENDED = "ACCOUNT_SUSPENDED"
  const val NOT_FOUND = "NOT_FOUND"
  const val ORDER_NOT_FOUND = "ORDER_NOT_FOUND"
  const val DUPLICATE_CLIENT_ORDER_ID = "DUPLICATE_CLIENT_ORDER_ID"
  const val ORDER_ALREADY_CLOSED = "ORDER_ALREADY_CLOSED"
  const val INSUFFICIENT_FUNDS = "INSUFFICIENT_FUNDS"
  const val REJECTED = "REJECTED"
  const val CANCEL_ALL_FAILED = "CANCEL_ALL_FAILED"
  const val RATE_LIMITED = "RATE_LIMITED"
  const val SLOW_CONSUMER = "SLOW_CONSUMER"
  const val UNAVAILABLE = "UNAVAILABLE"
  const val VENUE_CLOSED_STREAM = "VENUE_CLOSED_STREAM"
  const val UPSTREAM_TIMEOUT = "UPSTREAM_TIMEOUT"
  const val UPSTREAM_FAILURE = "UPSTREAM_FAILURE"
  const val UNEXPECTED_ERROR = "UNEXPECTED_ERROR"
}
