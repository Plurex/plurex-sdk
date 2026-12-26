// The paper quickstart: submit a paper order, read it back and cancel it.
//
// Put a paper account's API key in the environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET.
// The account is on the paper host bybit-paper and has funds.
//
//     dotnet run QuickstartPaper.cs
//
// It calls Plurex Cloud at app.plurex.io:443, and needs no gateway. To call a gateway that has the
// paper plugin instead, set PLUREX_GATEWAY to its address.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using System.Globalization;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;

// endregion

// region connect
GrpcChannel channel;

// endregion

// Set where the examples are checked, to call a gateway instead.
if (Environment.GetEnvironmentVariable("PLUREX_GATEWAY") is { } address)
    channel = GrpcChannel.ForAddress($"http://{address}");
else
    // region connect
    channel = GrpcChannel.ForAddress("https://app.plurex.io");

// endregion

// region connect
var client = new GatewayClient(channel);

foreach (var host in (await client.Hosts.ListHostsAsync(new ListHostsRequest())).Items)
    Console.WriteLine($"{host.Id} models {host.Paper?.ModelHostId} provider {host.ProviderId}");

// endregion

// region rules
var btcPerp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};

var market = (
    await client.Hosts.GetMarketAsync(
        new GetMarketRequest { HostId = "bybit-paper", Instrument = btcPerp }
    )
).Market;
var limit = market.OrderTypes.Limit;

Console.WriteLine($"status {market.Status.StatusCase}");
Console.WriteLine(
    $"tick {limit.Price.Increment} size step {limit.Size.Increment} min size {limit.Size.Min}"
);

// endregion
Debug.Assert(market.Status.StatusCase == MarketStatus.StatusOneofCase.Open);

// region submit
var credential = new PaperApiKeyCredential(
    "bybit-paper",
    Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
    Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
);
var account = client.Account(credential);

// A decimal is text, written with a point whatever the language of the machine.
var tick = decimal.Parse(limit.Price.Increment, NumberStyles.Float, CultureInfo.InvariantCulture);
var price = decimal.Floor(50000 / tick) * tick;

var newOrder = new NewOrder
{
    Instrument = btcPerp,
    Side = OrderSide.Buy,
    ReduceOnly = false,
    Limit = new NewOrder.Types.Limit
    {
        Size = limit.Size.HasMin ? limit.Size.Min : limit.Size.Increment,
        Price = price.ToString(CultureInfo.InvariantCulture),
        TimeInForce = LimitOrderTif.Gtc,
        PostOnly = false,
    },
};
var order = (await account.SubmitOrderAsync(new SubmitOrderRequest { Order = newOrder })).Order;

Console.WriteLine($"submitted {order.Id} {order.State}");

// endregion

// region read-and-cancel
var byId = new GetOrderRequest { ById = new GetOrderRequest.Types.ById { OrderId = order.Id } };
var read = (await account.GetOrderAsync(byId)).Order;
Console.WriteLine($"read {read.Id} {read.State} {read.Limit.Price}");

await account.CancelOrderAsync(
    new CancelOrderRequest { ById = new CancelOrderRequest.Types.ById { OrderId = read.Id } }
);

// endregion

Debug.Assert(read.Id == order.Id);
Debug.Assert(
    decimal.Parse(read.Limit.Price, NumberStyles.Float, CultureInfo.InvariantCulture) == price
);
var closed = (await account.GetOrderAsync(byId)).Order;
Debug.Assert(closed.State == OrderState.Cancelled);
channel.Dispose();
