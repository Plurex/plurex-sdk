package io.plurex.sdk.execution.contract

import com.google.protobuf.Any
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.protobuf.StatusProto
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.hosts.v1.ErrorDetail as ErrorDetailP

// An error as the contract carries it: a gRPC status with an ErrorDetail in its details, and the
// gRPC status each code comes with as `errors.proto` lists it.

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
 * The exception a call fails with for this error: its gRPC status, with the error itself in the
 * status details.
 */
fun ExecutionError.toStatusException(): StatusException = toContract().toStatusException()

/**
 * The exception a call fails with for this error: its gRPC status, with the error itself in the
 * status details.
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
 * The error that a failed call carries, with its code as it was sent, whether or not this build
 * knows that code. Null when the status carries no error, as when the network raised it.
 */
fun Throwable.errorDetail(): ExecutionError? =
    StatusProto.fromThrowable(this)
        ?.detailsList
        ?.firstOrNull { it.`is`(ErrorDetailP::class.java) }
        ?.unpack(ErrorDetailP::class.java)
        ?.toModel()

/**
 * The exception a host throws for this failed call. If the status carries an error, the exception
 * has that error. If it carries no error, the status was raised somewhere between this client and
 * the other side, and its gRPC status says what happened: the other side could not be reached, did
 * not answer in time, or failed.
 */
fun StatusException.toExecutionHostException(): ExecutionHostException = failedCall(this, status)

/** As [StatusException.toExecutionHostException], for a call made without coroutines. */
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
