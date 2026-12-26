// Find the venue a host's market trades on, and read both statuses.
//
// Start a gateway that has a host's plugin and its venue's first. This example needs no API key,
// because reading hosts, venues and their markets needs none.
//
//     dotnet run HostsAndVenues.cs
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
using Venues = Plurex.Execution.Venues.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// endregion

// region venue-of-market
var btcPerp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};

// The host's market: how it is traded, and the venue it trades on.
var hostMarket = (
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest { HostId = "bybit", Instrument = btcPerp }
    )
).Market;

// That venue's market of the same instrument: where its data is read.
var venueMarket = (
    await gateway.Venues.GetMarketAsync(
        new Venues.GetMarketRequest { VenueId = hostMarket.VenueId, Instrument = btcPerp }
    )
).Market;

// endregion
Debug.Assert(venueMarket.Instrument.Equals(hostMarket.Instrument));

// region statuses
var takesOrders = hostMarket.Status.StatusCase == MarketStatus.StatusOneofCase.Open;
var isTrading = venueMarket.Status.StatusCase == Venues.MarketStatus.StatusOneofCase.Trading;

// endregion
Debug.Assert(takesOrders && isTrading);
