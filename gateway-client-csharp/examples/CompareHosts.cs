// Compare a paper host with the host it models: their capabilities, and one market's order rules
// and settings.
//
// Start a gateway that has the paper plugin and the plugin of the exchange that the paper host
// bybit-paper models. This example needs no API key, because reading hosts and markets needs none.
//
//     dotnet run CompareHosts.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using System.Text.Json.Nodes;
using Google.Protobuf;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;

// A message as {dotted field name: value}. A field that is false or absent is left out. Lists are
// sorted.
static Dictionary<string, string> Flat(IMessage message)
{
    var settings = JsonFormatter.Settings.Default.WithPreserveProtoFieldNames(true);
    var flat = new Dictionary<string, string>();
    void Walk(JsonObject value, string prefix)
    {
        foreach (var (name, inner) in value)
        {
            if (inner is JsonObject nested)
                Walk(nested, $"{prefix}{name}.");
            else if (inner is JsonArray list)
                flat[prefix + name] = string.Join(", ", list.Select(each => $"{each}").Order());
            else
                flat[prefix + name] = $"{inner}";
        }
    }
    Walk(JsonNode.Parse(new JsonFormatter(settings).Format(message))!.AsObject(), "");
    return flat;
}

static Dictionary<string, (string? OnPaper, string? OnModel)> Differences(
    IMessage onPaper,
    IMessage onModel
)
{
    var (a, b) = (Flat(onPaper), Flat(onModel));
    return a
        .Keys.Union(b.Keys)
        .Order(StringComparer.Ordinal)
        .Select(name => (name, values: (a.GetValueOrDefault(name), b.GetValueOrDefault(name))))
        .Where(each => each.values.Item1 != each.values.Item2)
        .ToDictionary(each => each.name, each => each.values);
}

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// endregion

// region compare
var hosts = (await gateway.Hosts.ListHostsAsync(new ListHostsRequest())).Items.ToDictionary(host =>
    host.Id
);

var paper = hosts["bybit-paper"];
var model = hosts[paper.Paper.ModelHostId];

Console.WriteLine("Capabilities");
foreach (var (name, on) in Differences(paper.Capabilities, model.Capabilities))
    Console.WriteLine($"  {name}: paper={on.OnPaper} model={on.OnModel}");

var btcPerp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};
async Task<Market> MarketOf(Host host, Instrument instrument) =>
    (
        await gateway.Hosts.GetMarketAsync(
            new GetMarketRequest { HostId = host.Id, Instrument = instrument }
        )
    ).Market;
var onPaper = await MarketOf(paper, btcPerp);
var onModel = await MarketOf(model, btcPerp);

Console.WriteLine("Order rules and settings");
foreach (var (name, on) in Differences(onPaper, onModel))
    Console.WriteLine($"  {name}: paper={on.OnPaper} model={on.OnModel}");

// endregion

// Two hosts differ at least in their IDs, and a market differs from another market.
Debug.Assert(Differences(paper, model)["id"] == ("bybit-paper", paper.Paper.ModelHostId));
var btcSpot = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Spot = new Instrument.Types.Spot(),
};
Debug.Assert(Differences(onModel, await MarketOf(model, btcSpot)).ContainsKey("symbol"));
