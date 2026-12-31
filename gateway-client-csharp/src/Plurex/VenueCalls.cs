using Google.Protobuf;
using Grpc.Core;
using Grpc.Core.Interceptors;

namespace Plurex;

/// <summary>Puts a venue's ID in each request that has a place for one.</summary>
internal sealed class VenueCalls(string venueId) : Interceptor
{
    public override TResponse BlockingUnaryCall<TRequest, TResponse>(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        BlockingUnaryCallContinuation<TRequest, TResponse> continuation
    ) => continuation(OfVenue(request), context);

    public override AsyncUnaryCall<TResponse> AsyncUnaryCall<TRequest, TResponse>(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        AsyncUnaryCallContinuation<TRequest, TResponse> continuation
    ) => continuation(OfVenue(request), context);

    public override AsyncServerStreamingCall<TResponse> AsyncServerStreamingCall<
        TRequest,
        TResponse
    >(
        TRequest request,
        ClientInterceptorContext<TRequest, TResponse> context,
        AsyncServerStreamingCallContinuation<TRequest, TResponse> continuation
    ) => continuation(OfVenue(request), context);

    /// <summary>A copy of the request that names the venue. The caller's request is not changed.</summary>
    private TRequest OfVenue<TRequest>(TRequest request)
        where TRequest : class
    {
        if (
            request is not IMessage message
            || message.Descriptor.FindFieldByName("venue_id") is not { } field
        )
            return request;
        var named = (string)field.Accessor.GetValue(message);
        if (named != "" && named != venueId)
            throw new ArgumentException(
                $"The request names the venue {named}, not {venueId}",
                nameof(request)
            );
        var copy = ((IDeepCloneable<TRequest>)request).Clone();
        field.Accessor.SetValue((IMessage)copy, venueId);
        return copy;
    }
}
