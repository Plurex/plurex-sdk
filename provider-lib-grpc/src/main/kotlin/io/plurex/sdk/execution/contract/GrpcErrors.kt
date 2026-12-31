package io.plurex.sdk.execution.contract

import com.google.protobuf.Any
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.protobuf.StatusProto
import io.plurex.sdk.common.v1.ErrorDetail as ErrorDetailP
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException

// Converts errors to and from the contract's form: a gRPC status with an ErrorDetail in its
// details. The gRPC status for each code is the one that `errors.proto` lists.

private val GRPC_STATUS_OF: Map<String, Status.Code> =
    mapOf(
        ErrorCodes.INVALID_REQUEST to Status.Code.INVALID_ARGUMENT,
        ErrorCodes.VALIDATION_FAILED to Status.Code.INVALID_ARGUMENT,
        ErrorCodes.INVALID_CREDENTIAL to Status.Code.UNAUTHENTICATED,
        ErrorCodes.NOT_SUPPORTED to Status.Code.UNIMPLEMENTED,
        ErrorCodes.CREDENTIAL_REJECTED to Status.Code.UNAUTHENTICATED,
        ErrorCodes.ACCESS_DENIED to Status.Code.PERMISSION_DENIED,
        ErrorCodes.ACCOUNT_SUSPENDED to Status.Code.PERMISSION_DENIED,
        ErrorCodes.NOT_FOUND to Status.Code.NOT_FOUND,
        ErrorCodes.ORDER_NOT_FOUND to Status.Code.NOT_FOUND,
        ErrorCodes.DUPLICATE_CLIENT_ORDER_ID to Status.Code.ALREADY_EXISTS,
        ErrorCodes.ORDER_ALREADY_CLOSED to Status.Code.FAILED_PRECONDITION,
        ErrorCodes.INSUFFICIENT_FUNDS to Status.Code.FAILED_PRECONDITION,
        ErrorCodes.REJECTED to Status.Code.FAILED_PRECONDITION,
        ErrorCodes.CANCEL_ALL_FAILED to Status.Code.ABORTED,
        ErrorCodes.RATE_LIMITED to Status.Code.RESOURCE_EXHAUSTED,
        ErrorCodes.SLOW_CONSUMER to Status.Code.RESOURCE_EXHAUSTED,
        ErrorCodes.UNAVAILABLE to Status.Code.UNAVAILABLE,
        ErrorCodes.VENUE_CLOSED_STREAM to Status.Code.UNAVAILABLE,
        ErrorCodes.UPSTREAM_TIMEOUT to Status.Code.DEADLINE_EXCEEDED,
        ErrorCodes.UPSTREAM_FAILURE to Status.Code.UNKNOWN,
        ErrorCodes.UNEXPECTED_ERROR to Status.Code.INTERNAL,
    )

/**
 * The gRPC status that goes with the error code [code]. A code that the contract does not list gets
 * `UNKNOWN`.
 */
fun grpcStatusOf(code: String): Status.Code = GRPC_STATUS_OF[code] ?: Status.Code.UNKNOWN

/**
 * The exception that a call fails with for this error. It has the error's gRPC status, with the
 * error itself in the status details.
 */
fun ExecutionError.toStatusException(): StatusException = toContract().toStatusException()

/**
 * The exception that a call fails with for this error. It has the error's gRPC status, with the
 * error itself in the status details.
 */
fun ErrorDetailP.toStatusException(): StatusException =
    StatusProto.toStatusException(
        com.google.rpc.Status.newBuilder()
            .setCode(grpcStatusOf(code).value())
            .setMessage(message)
            .addDetails(Any.pack(this))
            .build())

fun ExecutionHostException.toStatusException(): StatusException = error.toStatusException()

/**
 * The error that a failed call carries. Its code is kept as it was sent, even if this build does
 * not know that code. Null when the status carries no error, for example when the network caused
 * the failure.
 */
fun Throwable.errorDetail(): ExecutionError? =
    StatusProto.fromThrowable(this)
        ?.detailsList
        ?.firstOrNull { it.`is`(ErrorDetailP::class.java) }
        ?.unpack(ErrorDetailP::class.java)
        ?.toModel()

/**
 * The exception that a host throws for this failed call. If the status carries an error, the
 * exception has that error. If it does not, something between this client and the server caused the
 * failure. The gRPC status then says what happened: the server could not be reached, did not answer
 * in time, or failed.
 */
fun StatusException.toExecutionHostException(): ExecutionHostException = failedCall(this, status)

/**
 * Does the same as [StatusException.toExecutionHostException], for a call made without coroutines.
 */
fun StatusRuntimeException.toExecutionHostException(): ExecutionHostException =
    failedCall(this, status)

private fun failedCall(thrown: Exception, status: Status): ExecutionHostException {
  val error =
      thrown.errorDetail()
          ?: ExecutionError(
              when (status.code) {
                Status.Code.UNAVAILABLE -> ErrorCodes.UNAVAILABLE
                Status.Code.DEADLINE_EXCEEDED -> ErrorCodes.UPSTREAM_TIMEOUT
                else -> ErrorCodes.UPSTREAM_FAILURE
              },
              "The server the call was passed on to answered ${status.code} with no error " +
                  "detail",
          )
  return ExecutionHostException(error, thrown)
}
