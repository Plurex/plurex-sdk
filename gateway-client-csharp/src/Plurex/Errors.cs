using Google.Protobuf.WellKnownTypes;
using Grpc.Core;
using Plurex.Common.V1;
using RpcStatus = Google.Rpc.Status;

namespace Plurex;

/// <summary>
/// The codes an <see cref="ErrorDetail"/> carries, as listed in the contract's <c>errors.proto</c>.
/// A code not listed here was added after this client was built: handle it by the gRPC status it
/// came with.
/// </summary>
public static class ErrorCodes
{
    /// <summary><c>INVALID_REQUEST</c></summary>
    public const string InvalidRequest = "INVALID_REQUEST";

    /// <summary><c>VALIDATION_FAILED</c></summary>
    public const string ValidationFailed = "VALIDATION_FAILED";

    /// <summary><c>INVALID_CREDENTIAL</c></summary>
    public const string InvalidCredential = "INVALID_CREDENTIAL";

    /// <summary><c>NOT_SUPPORTED</c></summary>
    public const string NotSupported = "NOT_SUPPORTED";

    /// <summary><c>CREDENTIAL_REJECTED</c></summary>
    public const string CredentialRejected = "CREDENTIAL_REJECTED";

    /// <summary><c>ACCESS_DENIED</c></summary>
    public const string AccessDenied = "ACCESS_DENIED";

    /// <summary><c>ACCOUNT_SUSPENDED</c></summary>
    public const string AccountSuspended = "ACCOUNT_SUSPENDED";

    /// <summary><c>NOT_FOUND</c></summary>
    public const string NotFound = "NOT_FOUND";

    /// <summary><c>ORDER_NOT_FOUND</c></summary>
    public const string OrderNotFound = "ORDER_NOT_FOUND";

    /// <summary><c>DUPLICATE_CLIENT_ORDER_ID</c></summary>
    public const string DuplicateClientOrderId = "DUPLICATE_CLIENT_ORDER_ID";

    /// <summary><c>ORDER_ALREADY_CLOSED</c></summary>
    public const string OrderAlreadyClosed = "ORDER_ALREADY_CLOSED";

    /// <summary><c>INSUFFICIENT_FUNDS</c></summary>
    public const string InsufficientFunds = "INSUFFICIENT_FUNDS";

    /// <summary><c>REJECTED</c></summary>
    public const string Rejected = "REJECTED";

    /// <summary><c>CANCEL_ALL_FAILED</c></summary>
    public const string CancelAllFailed = "CANCEL_ALL_FAILED";

    /// <summary><c>RATE_LIMITED</c></summary>
    public const string RateLimited = "RATE_LIMITED";

    /// <summary><c>SLOW_CONSUMER</c></summary>
    public const string SlowConsumer = "SLOW_CONSUMER";

    /// <summary><c>UNAVAILABLE</c></summary>
    public const string Unavailable = "UNAVAILABLE";

    /// <summary><c>VENUE_CLOSED_STREAM</c></summary>
    public const string VenueClosedStream = "VENUE_CLOSED_STREAM";

    /// <summary><c>UPSTREAM_TIMEOUT</c></summary>
    public const string UpstreamTimeout = "UPSTREAM_TIMEOUT";

    /// <summary><c>UPSTREAM_FAILURE</c></summary>
    public const string UpstreamFailure = "UPSTREAM_FAILURE";

    /// <summary><c>UNEXPECTED_ERROR</c></summary>
    public const string UnexpectedError = "UNEXPECTED_ERROR";
}

/// <summary>Reads the error a failed call carries.</summary>
public static class Errors
{
    /// <summary>
    /// The error a refusal carries; null when the status carries none, as with a network error.
    /// </summary>
    public static ErrorDetail? GetErrorDetail(this RpcException failed)
    {
        foreach (var detail in failed.GetRpcStatus()?.Details ?? [])
            if (detail.TryUnpack<ErrorDetail>(out var found))
                return found;
        return null;
    }

    /// <summary>
    /// A refusal with <paramref name="detail"/> in its status, as one from the gateway arrives.
    /// </summary>
    internal static RpcException Refusal(StatusCode code, ErrorDetail detail) =>
        new RpcStatus
        {
            Code = (int)code,
            Message = detail.Message,
            Details = { Any.Pack(detail) },
        }.ToRpcException();
}
