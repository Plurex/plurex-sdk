using Grpc.Core;
using Grpc.Core.Interceptors;

namespace Plurex;

/// <summary>Sends a credential with each call, in its metadata.</summary>
internal sealed class CredentialCalls(AccountCredential credential) : Interceptor
{
    private readonly byte[] _credential = credential.ToByteArray();

    public override TResponse BlockingUnaryCall<TRequest, TResponse>(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        BlockingUnaryCallContinuation<TRequest, TResponse> continuation
    ) => continuation(request, WithCredential(context));

    public override AsyncUnaryCall<TResponse> AsyncUnaryCall<TRequest, TResponse>(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        AsyncUnaryCallContinuation<TRequest, TResponse> continuation
    ) => continuation(request, WithCredential(context));

    public override AsyncServerStreamingCall<TResponse> AsyncServerStreamingCall<
        TRequest,
        TResponse
    >(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        AsyncServerStreamingCallContinuation<TRequest, TResponse> continuation
    ) => continuation(request, WithCredential(context));

    /// <summary>The call with the credential beside the caller's own metadata, which is not changed.</summary>
    private ClientInterceptorContext<TRequest, TResponse> WithCredential<TRequest, TResponse>(
        ClientInterceptorContext<TRequest, TResponse> context
    )
        where TRequest : class
        where TResponse : class
    {
        var headers = new Metadata();
        foreach (var entry in context.Options.Headers ?? [])
            headers.Add(entry);
        headers.Add(GatewayClient.CredentialMetadataKey, _credential);
        return new(context.Method, context.Host, context.Options.WithHeaders(headers));
    }
}
