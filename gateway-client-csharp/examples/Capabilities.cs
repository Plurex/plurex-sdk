// Read what a host, its market and the market's venue declare, and branch on it.
//
// Start a gateway that has a host's plugin and its venue's first. This example needs no API key,
// because reading capabilities needs none.
//
//     dotnet run Capabilities.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*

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

static void Branch(Host host)
{
    // region branch
    if (host.Id == "bybit") // never: this breaks on the next exchange
    { /* ... */
    }
    if (host.Capabilities.GetOrder.SupportsByClientOrderId) // read, then branch
    { /* ... */
    }
    // endregion
}

// region find-by-client-order-id
// The request this host takes for a client order ID, or null where it takes none.
static GetOrderRequest? FindByClientOrderId(Host host, Instrument instrument, string clientOrderId)
{
    var can = host.Capabilities.GetOrder;
    if (can.SupportsByClientOrderId)
        return new GetOrderRequest
        {
            ByClientOrderId = new GetOrderRequest.Types.ByClientOrderId
            {
                ClientOrderId = clientOrderId,
            },
        };
    if (can.SupportsByClientOrderIdForInstrument)
        return new GetOrderRequest
        {
            ByClientOrderIdForInstrument = new GetOrderRequest.Types.ByClientOrderIdForInstrument
            {
                Instrument = instrument,
                ClientOrderId = clientOrderId,
            },
        };
    return null;
}

// endregion

// region market-and-venue
var btcPerp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};
var host = (await gateway.Hosts.ListHostsAsync(new ListHostsRequest())).Items[0];

var market = (
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest { HostId = host.Id, Instrument = btcPerp }
    )
).Market;

var types = market.OrderTypes;
var postOnly = types.Limit.Options.SupportsPostOnly;
var hasMarketOrders = types.Market is not null;
var canSetLeverage =
    host.Capabilities.SupportsSetMarketLeverage
    && market.SettingSpecs.Leverage is { HasSetEffectScope: true };
var alwaysListsUntraded = market.UntradedClosedOrdersListed.Always is not null;

var venueMarket = (
    await gateway.Venues.GetMarketAsync(
        new Venues.GetMarketRequest { VenueId = market.VenueId, Instrument = btcPerp }
    )
).Market;

var data = venueMarket.Data;
var streamsTopOfBook = data.OrderBookL1 is { HasSubscribeSource: true };
var madeByTheGateway =
    streamsTopOfBook && data.OrderBookL1.SubscribeSource == Venues.DataSource.Emulated;
var hasMarkPrice = data.Prices.Mark is { HasGetSource: true };

// endregion

Branch(host);

// What the gateway's first host, its BTC perpetual and that market's venue declare.
Debug.Assert(FindByClientOrderId(host, btcPerp, "grid-buy-0041")!.ByClientOrderId is not null);
Debug.Assert(postOnly && hasMarketOrders && canSetLeverage && alwaysListsUntraded);
Debug.Assert(streamsTopOfBook && !madeByTheGateway && hasMarkPrice);
