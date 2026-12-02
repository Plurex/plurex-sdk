package io.plurex.sdk.gateway.client

import com.google.protobuf.Any
import io.grpc.StatusException
import io.grpc.protobuf.StatusProto
import io.plurex.sdk.execution.hosts.v1.ErrorDetail

/**
 * The codes an [ErrorDetail] carries, as the contract lists them in `errors.proto`. A code that is
 * not here was added after this client was built: handle it by the gRPC status it came with.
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

/** The error a refusal carries; null when the status has none, as one raised by the network. */
val StatusException.errorDetail: ErrorDetail?
  get() =
      StatusProto.fromThrowable(this)
          ?.detailsList
          ?.firstOrNull { it.`is`(ErrorDetail::class.java) }
          ?.unpack(ErrorDetail::class.java)

/** A refusal with [detail] in its status, as one from the gateway arrives. */
internal fun refusal(grpcCode: com.google.rpc.Code, detail: ErrorDetail): StatusException =
    StatusProto.toStatusException(
        com.google.rpc.Status.newBuilder()
            .setCode(grpcCode.number)
            .setMessage(detail.message)
            .addDetails(Any.pack(detail))
            .build())
