// The gateway quickstart: list a gateway's hosts and venues, read an order book with no key, then
// call an exchange account and a paper account.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
// environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper.
//
//     dotnet run QuickstartGateway.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;
using Plurex.Execution.Venues.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// endregion

// region list
foreach (var host in (await gateway.Hosts.ListHostsAsync(new ListHostsRequest())).Items)
{
    var venues = string.Join(" ", host.VenueIds);
    Console.WriteLine($"host {host.Id} provider {host.ProviderId} venues {venues}");
}

foreach (var venue in (await gateway.Venues.ListVenuesAsync(new ListVenuesRequest())).Items)
    Console.WriteLine($"venue {venue.Id} takes a credential: {venue.Credential is not null}");

// endregion

// region order-book
var btcPerp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};

var book = (
    await gateway.Venues.GetOrderBookL2Async(
        new GetOrderBookL2Request { VenueId = "bybit", Instrument = btcPerp }
    )
).OrderBook;
Console.WriteLine($"best bid {book.Bids[0].Price} best ask {book.Asks[0].Price}");

// endregion

// region account
var bybit = new ApiKeyCredential(
    "bybit",
    Environment.GetEnvironmentVariable("BYBIT_API_KEY")!,
    Environment.GetEnvironmentVariable("BYBIT_API_SECRET")!
);
var account = gateway.Account(bybit);

foreach (var wallet in (await account.ListWalletsAsync(new ListWalletsRequest())).Items)
    Console.WriteLine($"{wallet.Asset} {wallet.Total} {wallet.Available}");

// endregion

// region paper
var paper = new PaperApiKeyCredential(
    "bybit-paper",
    Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
    Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
);
var wallets = (await gateway.Account(paper).ListWalletsAsync(new ListWalletsRequest())).Items;

// endregion

Debug.Assert(wallets.Count > 0);
