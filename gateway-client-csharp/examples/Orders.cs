// Place, find and cancel orders, and recover when a submit has no clear outcome.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-
// paper and has funds.
//
//     dotnet run Orders.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*

// region setup
using System.Diagnostics;
using System.Globalization;
using Grpc.Core;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// The credential names the provider and holds the key. It is all that says which account a call
// is for.
var credential = new PaperApiKeyCredential(
    "bybit-paper",
    Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
    Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
);
var account = gateway.Account(credential);
var btcPerp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};

// A decimal is text, written with a point whatever the language of the machine.
static decimal Parse(string text) =>
    decimal.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture);
static string Text(decimal value) => value.ToString(CultureInfo.InvariantCulture);

// endregion

// region rules
var market = (
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest { HostId = "bybit-paper", Instrument = btcPerp }
    )
).Market;
Debug.Assert(market.Status.StatusCase == MarketStatus.StatusOneofCase.Open);

var rules = market.OrderTypes.Limit;
var tick = Parse(rules.Price.Increment);

// An example price, put on the market's tick.
var price = Text(decimal.Floor(58000.123m / tick) * tick);

// The least size, where the host publishes one.
var size = rules.Size.HasMin ? rules.Size.Min : rules.Size.Increment;
var postOnly = rules.Options.SupportsPostOnly;
Debug.Assert(rules.Options.SupportedTimeInForce.Contains(LimitOrderTif.Gtc));

// endregion

// region submit-limit
var gridBuy = new NewOrder
{
    Instrument = btcPerp,
    Side = OrderSide.Buy,
    ReduceOnly = false,
    ClientOrderId = "grid-buy-0041",
    Limit = new NewOrder.Types.Limit
    {
        Size = size,
        Price = price,
        TimeInForce = LimitOrderTif.Gtc,
        PostOnly = postOnly,
    },
};
var order = (await account.SubmitOrderAsync(new SubmitOrderRequest { Order = gridBuy })).Order;
Console.WriteLine($"{order.Id} {order.State}");

// endregion

// region market-by-notional
var btcSpot = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Spot = new Instrument.Types.Spot(),
};
var buy250Usdt = new NewOrder
{
    Instrument = btcSpot,
    Side = OrderSide.Buy,
    ReduceOnly = false,
    Market = new NewOrder.Types.Market
    {
        Sizing = new MarketSizing { Notional = "250" },
        TimeInForce = MarketOrderTif.Ioc,
    },
};

// endregion

// region trigger-market
var stop = new NewOrder
{
    Instrument = btcPerp,
    Side = OrderSide.Sell,
    ReduceOnly = true,
    ClientOrderId = "stop-0042",
    TriggerMarket = new NewOrder.Types.TriggerMarket
    {
        Sizing = new MarketSizing { Size = "0.010" },
        TimeInForce = MarketOrderTif.Ioc,
        Trigger = new Trigger
        {
            Price = "64900",
            Condition = TriggerCondition.RefPriceLte,
            Reference = TriggerReferencePrice.Mark,
        },
    },
};

// endregion

// region find
var found = (
    await account.GetOrderAsync(
        new GetOrderRequest
        {
            ByClientOrderId = new GetOrderRequest.Types.ByClientOrderId
            {
                ClientOrderId = "grid-buy-0041",
            },
        }
    )
).Order;

// endregion
Debug.Assert(found.Id == order.Id);

// region open-orders
var openOrders = await account.ListOpenOrdersAsync(
    new ListOpenOrdersRequest
    {
        ByInstrument = new ListOpenOrdersRequest.Types.ByInstrument { Instrument = btcPerp },
    }
);
foreach (var open in openOrders.Items)
    Console.WriteLine($"{open.Id} {open.State} {open.SizeTraded}");

// endregion

// region cancel
await account.CancelOrderAsync(
    new CancelOrderRequest { ById = new CancelOrderRequest.Types.ById { OrderId = order.Id } }
);

var cancelled = await account.CancelOrdersAsync(
    new CancelOrdersRequest
    {
        ByClientOrderIds = new CancelOrdersRequest.Types.ByClientOrderIds
        {
            ClientOrderIds = { "grid-buy-0041", "grid-buy-0042" },
        },
    }
);
foreach (var result in cancelled.Results)
{
    if (result.ResultCase == CancelResult.ResultOneofCase.Failed)
        Console.WriteLine($"{result.Identifier} {result.Failed.Error.Code}");
}

await account.CancelAllOrdersAsync(
    new CancelAllOrdersRequest
    {
        ByInstrument = new CancelAllOrdersRequest.Types.ByInstrument { Instrument = btcPerp },
    }
);

// endregion

// region submit-and-reconcile
StatusCode[] unclear =
[
    StatusCode.Unavailable, // UNAVAILABLE
    StatusCode.DeadlineExceeded, // UPSTREAM_TIMEOUT, or your own deadline
    StatusCode.Unknown, // UPSTREAM_FAILURE
    StatusCode.Internal, // UNEXPECTED_ERROR
    StatusCode.Cancelled, // the call was cut off before its answer
];
var hosts = (await gateway.Hosts.ListHostsAsync(new ListHostsRequest())).Items;
var host = hosts.Single(host => host.Id == "bybit-paper");

// The request this host takes to find an order by its client order ID.
GetOrderRequest Lookup(NewOrder order)
{
    var can = host.Capabilities.GetOrder;
    if (can.SupportsByClientOrderId)
        return new GetOrderRequest
        {
            ByClientOrderId = new GetOrderRequest.Types.ByClientOrderId
            {
                ClientOrderId = order.ClientOrderId,
            },
        };
    if (can.SupportsByClientOrderIdForInstrument)
        return new GetOrderRequest
        {
            ByClientOrderIdForInstrument = new GetOrderRequest.Types.ByClientOrderIdForInstrument
            {
                Instrument = order.Instrument,
                ClientOrderId = order.ClientOrderId,
            },
        };
    throw new NotSupportedException("This host cannot find an order by its client order ID");
}

// Submits an order that has a client order ID, and answers with the order. A state of Rejected
// with a SizeTraded of zero means that it was not placed. An RpcException means that it was
// refused. An OutcomeUnknownException means that it may have been placed.
async Task<Order> Submit(NewOrder newOrder, int looks = 5)
{
    static DateTime InTenSeconds() => DateTime.UtcNow.AddSeconds(10);
    var lookup = Lookup(newOrder);
    try
    {
        var request = new SubmitOrderRequest { Order = newOrder };
        return (await account.SubmitOrderAsync(request, deadline: InTenSeconds())).Order;
    }
    catch (RpcException failed) when (unclear.Contains(failed.StatusCode))
    {
        // Any other status is a refusal: it was not placed.
    }
    for (var look = 0; look < looks; look++)
    {
        await Task.Delay(TimeSpan.FromSeconds(1 << look));
        try
        {
            return (await account.GetOrderAsync(lookup, deadline: InTenSeconds())).Order;
        }
        catch (RpcException failed)
        {
            // Whatever the lookup failed with, it says nothing about the order. Look again.
            Console.WriteLine($"lookup failed: {failed.StatusCode}");
        }
    }
    throw new OutcomeUnknownException(newOrder.ClientOrderId);
}

// endregion

// The order types that are only built above are built as the contract has them.
Debug.Assert(buy250Usdt.TypeCase == NewOrder.TypeOneofCase.Market);
Debug.Assert(stop.TypeCase == NewOrder.TypeOneofCase.TriggerMarket);

var another = new NewOrder
{
    Instrument = btcPerp,
    Side = OrderSide.Buy,
    ReduceOnly = false,
    ClientOrderId = "grid-buy-0043",
    Limit = new NewOrder.Types.Limit
    {
        Size = size,
        Price = price,
        TimeInForce = LimitOrderTif.Gtc,
        PostOnly = postOnly,
    },
};
var placed = await Submit(another);
Console.WriteLine($"placed {placed.Id}");
await account.CancelOrderAsync(
    new CancelOrderRequest { ById = new CancelOrderRequest.Types.ById { OrderId = placed.Id } }
);

// region submit-and-reconcile

// The order may have been placed. Do not submit it again before you know.
class OutcomeUnknownException(string clientOrderId) : Exception(clientOrderId);
// endregion
