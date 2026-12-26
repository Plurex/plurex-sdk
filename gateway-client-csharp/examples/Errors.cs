// Read the error of a call that fails: its gRPC status, its code and its issues.
//
// Start a gateway first. This example needs no API key. The request it makes breaks a rule of the
// contract, so the client refuses it and it is never sent.
//
//     dotnet run Errors.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using Grpc.Core;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// endregion

ErrorDetail? read = null;

// region read-error
var lowercase = new Instrument
{
    Base = "btc",
    Quote = "USDT",
    Spot = new Instrument.Types.Spot(),
};
try
{
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest { HostId = "bybit", Instrument = lowercase }
    );
}
catch (RpcException error)
{
    var detail = error.GetErrorDetail();
    if (detail is null)
        throw; // no ErrorDetail: the connection failed, or your own deadline passed
    Console.WriteLine($"{error.StatusCode} {detail.Code}");
    foreach (var issue in detail.Issues)
        Console.WriteLine($"{issue.Path} - {issue.Message}");
    // endregion
    read = detail;
    // region read-error
}

// endregion

Debug.Assert(read?.Code == ErrorCodes.ValidationFailed);
Debug.Assert(read.Issues.Single().Path == "instrument.base");
