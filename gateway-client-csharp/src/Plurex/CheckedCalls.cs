using Google.Protobuf;
using Grpc.Core;
using Grpc.Core.Interceptors;

namespace Plurex;

/// <summary>
/// Holds every request to the rules written in the contract before it is sent, and sends a
/// credential with each call. A request that breaks a rule fails as the gateway would fail it: the
/// gateway sees nothing of it, the credential included.
/// </summary>
internal sealed class CheckedCalls(AccountCredential? credential) : Interceptor
{
    private readonly byte[]? _credential = credential?.ToByteArray();

    public override TResponse BlockingUnaryCall<TRequest, TResponse>(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        BlockingUnaryCallContinuation<TRequest, TResponse> continuation
    )
    {
        if (Refusal(request) is { } refusal)
            throw refusal;
        return continuation(request, WithCredential(context));
    }

    public override AsyncUnaryCall<TResponse> AsyncUnaryCall<TRequest, TResponse>(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        AsyncUnaryCallContinuation<TRequest, TResponse> continuation
    )
    {
        if (Refusal(request) is not { } refusal)
            return continuation(request, WithCredential(context));
        return new AsyncUnaryCall<TResponse>(
            Failed<TResponse>(refusal),
            Task.FromResult(new Metadata()),
            () => refusal.Status,
            () => refusal.Trailers,
            () => { }
        );
    }

    public override AsyncServerStreamingCall<TResponse> AsyncServerStreamingCall<
        TRequest,
        TResponse
    >(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        AsyncServerStreamingCallContinuation<TRequest, TResponse> continuation
    )
    {
        if (Refusal(request) is not { } refusal)
            return continuation(request, WithCredential(context));
        return new AsyncServerStreamingCall<TResponse>(
            new RefusedStream<TResponse>(refusal),
            Task.FromResult(new Metadata()),
            () => refusal.Status,
            () => refusal.Trailers,
            () => { }
        );
    }

    private static RpcException? Refusal<TRequest>(TRequest request) =>
        ContractRules.Broken((IMessage)request!) is { } broken
            ? Errors.Refusal(StatusCode.InvalidArgument, broken)
            : null;

    /// <summary>The call with the credential beside the caller's own metadata, which is not changed.</summary>
    private ClientInterceptorContext<TRequest, TResponse> WithCredential<TRequest, TResponse>(
        ClientInterceptorContext<TRequest, TResponse> context
    )
        where TRequest : class
        where TResponse : class
    {
        if (_credential is null)
            return context;
        var headers = new Metadata();
        foreach (var entry in context.Options.Headers ?? [])
            headers.Add(entry);
        headers.Add(GatewayClient.CredentialMetadataKey, _credential);
        return new(context.Method, context.Host, context.Options.WithHeaders(headers));
    }

    private static Task<T> Failed<T>(RpcException refusal)
    {
        var failed = Task.FromException<T>(refusal);
        // Looked at here, so that a caller who drops the call is not told of an exception nobody
        // saw.
        _ = failed.Exception;
        return failed;
    }

    private sealed class RefusedStream<T>(RpcException refusal) : IAsyncStreamReader<T>
    {
        public T Current =>
            throw new InvalidOperationException("The stream was refused, and has no message");

        public Task<bool> MoveNext(CancellationToken cancellationToken) => Failed<bool>(refusal);
    }
}
