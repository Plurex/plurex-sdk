// Build instruments, find a host's markets by instrument, and read what a size means.
//
// Start a gateway first. This example needs no API key, because reading a host's markets needs
// none.
//
//     dotnet run Instruments.cs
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

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// endregion

// region build
var spot = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Spot = new Instrument.Types.Spot(),
};
var perp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};
var inversePerp = new Instrument
{
    Base = "BTC",
    Quote = "USD",
    PerpInv = new Instrument.Types.PerpInv(),
};
var future = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Future = new Instrument.Types.Future { Expiry = "2027-03-26" },
};
var inverseFuture = new Instrument
{
    Base = "BTC",
    Quote = "USD",
    FutureInv = new Instrument.Types.FutureInv { Expiry = "2027-03-26" },
};

// endregion

// region type
var kind = perp.TypeCase; // Instrument.TypeOneofCase.Perp

// endregion
Debug.Assert(kind == Instrument.TypeOneofCase.Perp);
Debug.Assert(spot.TypeCase == Instrument.TypeOneofCase.Spot);
Debug.Assert(inversePerp.TypeCase == Instrument.TypeOneofCase.PerpInv);
Debug.Assert(future.TypeCase == Instrument.TypeOneofCase.Future);
Debug.Assert(inverseFuture.TypeCase == Instrument.TypeOneofCase.FutureInv);

// region find
var page = await gateway.Hosts.ListMarketsAsync(
    new ListMarketsRequest
    {
        HostId = "bybit",
        Quote = "USDT",
        Types_ = { InstrumentType.Perp },
    }
);
foreach (var each in page.Items)
    Console.WriteLine($"{each.Instrument.Base} {each.Instrument.Quote} {each.Symbol}");

// endregion
Debug.Assert(page.Items.Single().Instrument.Equals(perp));

// region contract-details
var market = (
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest { HostId = "bybit", Instrument = inversePerp }
    )
).Market;
var details = market.ContractDetails;
Console.WriteLine(
    $"{details.ContractType} {details.ContractSize} {details.ContractSizeAsset} "
        + $"settles in {details.SettlementAsset}"
);

// endregion
Debug.Assert(details.ContractType == ContractType.Inverse);
