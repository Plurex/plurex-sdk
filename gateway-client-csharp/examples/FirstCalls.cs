// First calls to a gateway: list its hosts and venues, and read the error of a call that fails.
//
// Start a gateway first. This example needs no API key, because listing hosts and venues needs
// none.
//
//     dotnet run FirstCalls.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*

using Grpc.Core;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;
using Plurex.Execution.Venues.V1;
using GetMarketRequest = Plurex.Execution.Hosts.V1.GetMarketRequest;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";

// The gateway runs on your own machine and does not use TLS there, so the address is http.
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// A host is an exchange or a broker that holds accounts and executes their orders.
// A list comes in pages. A page that is not the last has a cursor. Ask again with that cursor
// for the next page, until a page has none.
var hosts = new List<Host>();
var request = new ListHostsRequest();
while (true)
{
    var page = await gateway.Hosts.ListHostsAsync(request);
    hosts.AddRange(page.Items);
    if (!page.HasNextCursor)
        break;
    request.Cursor = page.NextCursor;
}

Console.WriteLine("Hosts:");
foreach (var host in hosts)
{
    // A provider is the company or service an API key is held with.
    // ProviderId names the provider whose API keys work on this host.
    Console.WriteLine($"  {host.Id} (takes the API keys of {host.ProviderId})");
}

// A venue is where a market trades and its price forms. You read market data from it.
Console.WriteLine("Venues:");
foreach (var venue in (await gateway.Venues.ListVenuesAsync(new ListVenuesRequest())).Items)
    Console.WriteLine($"  {venue.Id}");

// A call that fails throws RpcException. The gateway puts an error in it, with a code your
// program can act on and a message for a person to read.
try
{
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest
        {
            HostId = "bybit",
            Instrument = new Instrument
            {
                Base = "NOSUCHCOIN",
                Quote = "USDT",
                Spot = new Instrument.Types.Spot(),
            },
        }
    );
}
catch (RpcException failed)
{
    var error = failed.GetErrorDetail();
    if (error is null)
        // No error came with the failure, for example because the gateway is not running.
        throw;
    Console.WriteLine($"Reading NOSUCHCOIN-USDT on bybit failed: {error.Code}: {error.Message}");
    if (error.Code == ErrorCodes.NotFound)
        Console.WriteLine("The host has no such market.");
}
