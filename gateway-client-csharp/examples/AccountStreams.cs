// Follow an account's orders and the postings to its balances on its two streams, reconciling with
// a read when a stream opens. It runs until it is stopped.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-
// paper and has funds. The program places one small market order, so that both streams have
// something to report.
//
//     dotnet run AccountStreams.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using Grpc.Core;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// The credential names the provider and holds the key. It is all that says which account a call
// is for. A stream is given it once, when it is opened.
var credential = new PaperApiKeyCredential(
    "bybit-paper",
    Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
    Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
);
var account = gateway.Account(credential);

// endregion

// region orders
// Statuses that opening the stream again does not change.
StatusCode[] final =
[
    StatusCode.Unauthenticated,
    StatusCode.PermissionDenied,
    StatusCode.Unimplemented,
    StatusCode.NotFound,
];
var openOrders = new Dictionary<string, Order>(); // by order ID
var toRead = new HashSet<string>(); // the IDs of orders that closed while no stream was open

async Task ReadClosed(string orderId)
{
    var byId = new GetOrderRequest.Types.ById { OrderId = orderId };
    try
    {
        var gone = (await account.GetOrderAsync(new GetOrderRequest { ById = byId })).Order;
        toRead.Remove(orderId);
        Console.WriteLine($"while away {gone.Id} {gone.State}");
    }
    catch (RpcException failed)
    {
        // The other orders are still followed. This one is read again at the next reset, unless
        // the host does not have it.
        Console.WriteLine($"could not read {orderId} {failed.StatusCode}");
        if (failed.StatusCode == StatusCode.NotFound)
            toRead.Remove(orderId);
    }
}

async Task FollowOrders()
{
    while (true)
    {
        try
        {
            using var stream = account.SubscribeToOrders(new SubscribeToOrdersRequest());
            await foreach (var message in stream.ResponseStream.ReadAllAsync())
            {
                switch (message.MessageCase)
                {
                    case SubscribeToOrdersResponse.MessageOneofCase.Reset:
                        toRead.UnionWith(openOrders.Keys);
                        openOrders = message.Reset.Orders.ToDictionary(order => order.Id);
                        toRead.ExceptWith(openOrders.Keys);
                        foreach (var orderId in toRead.ToList())
                            await ReadClosed(orderId);
                        break;
                    case SubscribeToOrdersResponse.MessageOneofCase.Update:
                        var order = message.Update.Order;
                        if (order.State is OrderState.Pending or OrderState.Live)
                            openOrders[order.Id] = order;
                        else
                            openOrders.Remove(order.Id);
                        var change = message.Update.Change.ChangeCase;
                        Console.WriteLine($"{change} {order.Id} {order.State}");
                        break;
                }
            }
        }
        catch (RpcException ended) when (!final.Contains(ended.StatusCode))
        {
            await Task.Delay(TimeSpan.FromSeconds(1));
        }
    }
}

// endregion

// region transactions
var seen = new HashSet<string>(); // the IDs of the postings applied

void Apply(Transaction posting)
{
    if (seen.Add(posting.Id))
        Console.WriteLine($"{posting.Id} {posting.Amount.Value} {posting.Amount.Asset}");
}

async Task FollowTransactions()
{
    using var stream = account.SubscribeToTransactions(new SubscribeToTransactionsRequest());
    await foreach (var message in stream.ResponseStream.ReadAllAsync())
    {
        switch (message.MessageCase)
        {
            case SubscribeToTransactionsResponse.MessageOneofCase.Opened:
                var request = new ListTransactionsRequest();
                while (true)
                {
                    var page = await account.ListTransactionsAsync(request);
                    foreach (var posting in page.Items)
                        Apply(posting);
                    if (!page.HasNextCursor)
                        break;
                    request.Cursor = page.NextCursor;
                }
                break;
            case SubscribeToTransactionsResponse.MessageOneofCase.Transaction:
                Apply(message.Transaction);
                break;
        }
    }
}

// endregion

// Both streams are followed at once, and the order is placed once they have had time to open.
Task[] streams = [FollowOrders(), FollowTransactions()];
await Task.Delay(TimeSpan.FromSeconds(2));

// Buys a little of one market at once: an order for one stream, and its fee for the other.
await account.SubmitOrderAsync(
    new SubmitOrderRequest
    {
        Order = new NewOrder
        {
            Instrument = new Instrument
            {
                Base = "BTC",
                Quote = "USDT",
                Perp = new Instrument.Types.Perp(),
            },
            Side = OrderSide.Buy,
            ReduceOnly = false,
            Market = new NewOrder.Types.Market
            {
                Sizing = new MarketSizing { Size = "2" },
                TimeInForce = MarketOrderTif.Ioc,
            },
        },
    }
);
await await Task.WhenAny(streams);
