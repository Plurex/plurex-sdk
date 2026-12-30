package plurex

import (
	"google.golang.org/grpc/status"

	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
)

// The codes an ErrorDetail carries, as listed in the contract's errors.proto. A code not listed here was added after
// this client was built: handle it by the gRPC status it came with.
const (
	CodeInvalidRequest         = "INVALID_REQUEST"
	CodeValidationFailed       = "VALIDATION_FAILED"
	CodeInvalidCredential      = "INVALID_CREDENTIAL"
	CodeNotSupported           = "NOT_SUPPORTED"
	CodeCredentialRejected     = "CREDENTIAL_REJECTED"
	CodeAccessDenied           = "ACCESS_DENIED"
	CodeAccountSuspended       = "ACCOUNT_SUSPENDED"
	CodeNotFound               = "NOT_FOUND"
	CodeOrderNotFound          = "ORDER_NOT_FOUND"
	CodeDuplicateClientOrderID = "DUPLICATE_CLIENT_ORDER_ID"
	CodeOrderAlreadyClosed     = "ORDER_ALREADY_CLOSED"
	CodeInsufficientFunds      = "INSUFFICIENT_FUNDS"
	CodeRejected               = "REJECTED"
	CodeCancelAllFailed        = "CANCEL_ALL_FAILED"
	CodeRateLimited            = "RATE_LIMITED"
	CodeSlowConsumer           = "SLOW_CONSUMER"
	CodeUnavailable            = "UNAVAILABLE"
	CodeVenueClosedStream      = "VENUE_CLOSED_STREAM"
	CodeUpstreamTimeout        = "UPSTREAM_TIMEOUT"
	CodeUpstreamFailure        = "UPSTREAM_FAILURE"
	CodeUnexpectedError        = "UNEXPECTED_ERROR"
)

// ErrorDetail is the error a refusal carries, read from the status of a failed call. It is nil when the failure carries
// none, as with a network error, and for an error that is not a failed call's. Its methods can be called on nil, so
// ErrorDetail(err).GetCode() is empty where there is no error.
func ErrorDetail(err error) *commonv1.ErrorDetail {
	failed, ok := status.FromError(err)
	if !ok {
		return nil
	}
	for _, detail := range failed.Details() {
		if found, ok := detail.(*commonv1.ErrorDetail); ok {
			return found
		}
	}
	return nil
}
