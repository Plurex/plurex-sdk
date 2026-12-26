"""The error a failed call carries, read from its gRPC status."""

from __future__ import annotations

import grpc
from google.rpc import status_pb2

from plurex.common.v1.errors_pb2 import ErrorDetail

# The trailing metadata entry gRPC carries a status's details in, as a serialized google.rpc.Status.
_STATUS_DETAILS_KEY = "grpc-status-details-bin"


class ErrorCodes:
    """The codes an `ErrorDetail` carries, as listed in the contract's `errors.proto`.

    A code not listed here was added after this client was built: handle it by the gRPC status it
    came with.
    """

    INVALID_REQUEST = "INVALID_REQUEST"
    VALIDATION_FAILED = "VALIDATION_FAILED"
    INVALID_CREDENTIAL = "INVALID_CREDENTIAL"
    NOT_SUPPORTED = "NOT_SUPPORTED"
    CREDENTIAL_REJECTED = "CREDENTIAL_REJECTED"
    ACCESS_DENIED = "ACCESS_DENIED"
    ACCOUNT_SUSPENDED = "ACCOUNT_SUSPENDED"
    NOT_FOUND = "NOT_FOUND"
    ORDER_NOT_FOUND = "ORDER_NOT_FOUND"
    DUPLICATE_CLIENT_ORDER_ID = "DUPLICATE_CLIENT_ORDER_ID"
    ORDER_ALREADY_CLOSED = "ORDER_ALREADY_CLOSED"
    INSUFFICIENT_FUNDS = "INSUFFICIENT_FUNDS"
    REJECTED = "REJECTED"
    CANCEL_ALL_FAILED = "CANCEL_ALL_FAILED"
    RATE_LIMITED = "RATE_LIMITED"
    SLOW_CONSUMER = "SLOW_CONSUMER"
    UNAVAILABLE = "UNAVAILABLE"
    VENUE_CLOSED_STREAM = "VENUE_CLOSED_STREAM"
    UPSTREAM_TIMEOUT = "UPSTREAM_TIMEOUT"
    UPSTREAM_FAILURE = "UPSTREAM_FAILURE"
    UNEXPECTED_ERROR = "UNEXPECTED_ERROR"


def error_detail(error: grpc.RpcError) -> ErrorDetail | None:
    """The error a refusal carries; None when the status carries none, as with a network error."""
    trailing = getattr(error, "trailing_metadata", None)
    for key, value in (trailing() if trailing else None) or ():
        if key == _STATUS_DETAILS_KEY:
            status = status_pb2.Status.FromString(value)
            for detail in status.details:
                if detail.Is(ErrorDetail.DESCRIPTOR):
                    found = ErrorDetail()
                    detail.Unpack(found)
                    return found
    return None
