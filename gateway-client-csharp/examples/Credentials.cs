// Build a credential for an exchange account and for a paper account, call an account with one, and
// choose what each venue is called with.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
// environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. It reads the exchange account and places no order.
//
//     dotnet run Credentials.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using Grpc.Net.Client;
using Plurex;
using Plurex.Execution.Hosts.V1;
using Plurex.Execution.Venues.V1;
using ListMarketsRequest = Plurex.Execution.Venues.V1.ListMarketsRequest;

var live = new ApiKeyCredential(
    "bybit",
    Environment.GetEnvironmentVariable("BYBIT_API_KEY")!,
    Environment.GetEnvironmentVariable("BYBIT_API_SECRET")!
);
var paper = new PaperApiKeyCredential(
    "bybit-paper",
    Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
    Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
);

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// Every call on this client carries the credential.
var account = gateway.Account(live);
var wallets = (await account.ListWalletsAsync(new ListWalletsRequest())).Items;

// endregion
Debug.Assert(wallets.Count > 0);
Debug.Assert(
    (await gateway.Account(paper).ListWalletsAsync(new ListWalletsRequest())).Items.Count > 0
);

// region venues
// Your credentials, by provider.
var keys = new Dictionary<string, AccountCredential> { ["bybit"] = live };

// For each venue you can read, what you make its reads and streams on.
var readable = new Dictionary<string, VenueService.VenueServiceClient>();
foreach (var venue in (await gateway.Venues.ListVenuesAsync(new ListVenuesRequest())).Items)
{
    if (venue.Credential is null)
        readable[venue.Id] = gateway.Venues;
    else if (keys.TryGetValue(venue.Credential.ProviderId, out var key))
        readable[venue.Id] = gateway.VenuesWith(key);
    else if (!venue.Credential.Required)
        readable[venue.Id] = gateway.Venues;
    // else: a venue you hold no key for
}

// endregion

var ofBybit = new ListMarketsRequest { VenueId = "bybit" };
Debug.Assert((await readable["bybit"].ListMarketsAsync(ofBybit)).Items.Count > 0);

// A venue that takes no credential ignores one that is sent.
Debug.Assert((await gateway.VenuesWith(live).ListMarketsAsync(ofBybit)).Items.Count > 0);
