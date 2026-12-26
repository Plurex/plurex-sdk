// The conventions of the contract, each on a real message: optional fields, enums, variants,
// decimals, times and paging.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-
// paper. It reads the account and places no order.
//
//     dotnet run Conventions.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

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

var credential = new PaperApiKeyCredential(
    "bybit-paper",
    Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
    Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
);
var account = gateway.Account(credential);
var btcSpot = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Spot = new Instrument.Types.Spot(),
};

// A decimal is text, written with a point whatever the language of the machine.
static decimal Parse(string text) =>
    decimal.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture);

// endregion

var ofSpot = new ListClosedOrdersRequest.Types.ByInstrument { Instrument = btcSpot };
var closed = await account.ListClosedOrdersAsync(
    new ListClosedOrdersRequest { ByInstrument = ofSpot }
);
foreach (var order in closed.Items)
{
    // region optional
    if (order.HasAveragePrice)
    {
        var average = Parse(order.AveragePrice);
        Console.WriteLine($"{order.Id} traded at {average}");
    }
    // endregion

    // region enums
    if (order.State == OrderState.Filled)
        Console.WriteLine($"{order.Id} is filled");
    else if (order.State is not (OrderState.Pending or OrderState.Live))
        Console.WriteLine($"{order.Id} is closed, or in a state this client does not know");
    // endregion
}

var orders = new Dictionary<string, Order>();
using var stream = account.SubscribeToOrders(new SubscribeToOrdersRequest());
await stream.ResponseStream.MoveNext();
var message = stream.ResponseStream.Current;

// region variants
switch (message.MessageCase)
{
    case SubscribeToOrdersResponse.MessageOneofCase.Reset:
        orders = message.Reset.Orders.ToDictionary(order => order.Id);
        break;
    case SubscribeToOrdersResponse.MessageOneofCase.Update:
        orders[message.Update.Order.Id] = message.Update.Order;
        break;
    case SubscribeToOrdersResponse.MessageOneofCase.None:
        break; // a variant this client does not know
}

// endregion
// A stream of orders starts with a reset.
Debug.Assert(message.MessageCase == SubscribeToOrdersResponse.MessageOneofCase.Reset);

{
    // region request-variant
    var request = new GetOrderRequest
    {
        ByClientOrderId = new GetOrderRequest.Types.ByClientOrderId
        {
            ClientOrderId = "my-order-1",
        },
    };
    // endregion
    Debug.Assert(request.QueryCase == GetOrderRequest.QueryOneofCase.ByClientOrderId);
}

await account.ListOpenOrdersAsync(
    new ListOpenOrdersRequest { Global = new ListOpenOrdersRequest.Types.Global() }
);

var fills = await account.ListFillsAsync(
    new ListFillsRequest
    {
        ByInstrument = new ListFillsRequest.Types.ByInstrument { Instrument = btcSpot },
    }
);
foreach (var fill in fills.Items)
{
    // region decimals
    var notional = Parse(fill.Price) * Parse(fill.Size);
    // endregion
    var executedAt = fill.ExecutedAt.ToDateTimeOffset();
    Console.WriteLine($"{fill.OrderId} traded {notional} at {executedAt:O}");
}

{
    // region paging
    var request = new ListMarketsRequest { HostId = "bybit" };
    while (true)
    {
        var page = await gateway.Hosts.ListMarketsAsync(request);
        foreach (var market in page.Items)
            Console.WriteLine(market.Symbol);
        if (!page.HasNextCursor)
            break;
        request.Cursor = page.NextCursor;
    }
    // endregion
}
