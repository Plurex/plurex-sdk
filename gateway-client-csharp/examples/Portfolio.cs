// Read an account: its balances, positions, margin and history, and set its leverage and position
// mode in one market.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-
// paper and has funds. The program buys a little of one market and sells it again, so that the
// account has something to read.
//
//     dotnet run Portfolio.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*

// region setup
using System.Diagnostics;
using System.Globalization;
using Google.Protobuf.Collections;
using Google.Protobuf.WellKnownTypes;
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
static decimal Parse(string text) => decimal.Parse(text, CultureInfo.InvariantCulture);

// endregion

// Trades two contracts of the market at once, and answers with the order.
async Task<Order> MarketOrder(OrderSide side, bool reduceOnly)
{
    var order = new NewOrder
    {
        Instrument = btcPerp,
        Side = side,
        ReduceOnly = reduceOnly,
        Market = new NewOrder.Types.Market
        {
            Sizing = new MarketSizing { Size = "2" },
            TimeInForce = MarketOrderTif.Ioc,
        },
    };
    return (await account.SubmitOrderAsync(new SubmitOrderRequest { Order = order })).Order;
}

// A position to read.
var bought = await MarketOrder(OrderSide.Buy, reduceOnly: false);

// region paging
// Every item of a paged listing. The call reads one page, puts the next page's cursor in its
// request, and answers with the items and whether there is a next page.
static async IAsyncEnumerable<T> Pages<T>(Func<Task<(RepeatedField<T> Items, bool More)>> call)
{
    bool more;
    do
    {
        (var items, more) = await call();
        foreach (var item in items)
            yield return item;
    } while (more);
}

// endregion

var assets = new List<string>();

// region wallets
var walletsRequest = new ListWalletsRequest();
var wallets = Pages(async () =>
{
    var page = await account.ListWalletsAsync(walletsRequest);
    walletsRequest.Cursor = page.NextCursor;
    return (page.Items, page.HasNextCursor);
});
await foreach (var wallet in wallets)
{
    Console.WriteLine($"{wallet.Asset} {wallet.Total} {wallet.Available}");
    // endregion
    assets.Add(wallet.Asset);
    // region wallets
}

// endregion
Debug.Assert(assets.Contains("USDT"));

var longSizes = new List<string?>();

// region positions
var positionsRequest = new ListOpenPositionsRequest();
var positions = Pages(async () =>
{
    var page = await account.ListOpenPositionsAsync(positionsRequest);
    positionsRequest.Cursor = page.NextCursor;
    return (page.Items, page.HasNextCursor);
});
await foreach (var position in positions)
{
    var market = $"{position.Instrument.Base} {position.Instrument.Quote}";
    if (position.LongSide is not null)
        Console.WriteLine($"{market} long {position.LongSide.Size}");
    if (position.ShortSide is not null)
        Console.WriteLine($"{market} short {position.ShortSide.Size}");
    // endregion
    longSizes.Add(position.LongSide?.Size);
    // region positions
}

// endregion
Debug.Assert(longSizes.Single() == "2");

// region margin
var marginsRequest = new ListMarginStatesRequest();
var margins = Pages(async () =>
{
    var page = await account.ListMarginStatesAsync(marginsRequest);
    marginsRequest.Cursor = page.NextCursor;
    return (page.Items, page.HasNextCursor);
});
await foreach (var group in margins)
{
    Console.WriteLine(
        $"{group.MarginGroupId} {group.CollateralValue} {group.InitialMargin} {group.ValueAsset}"
    );
    if (group.HasMaintenanceMarginUsage)
        Console.WriteLine($"  maintenance margin usage {group.MaintenanceMarginUsage}");
}

// endregion

// region market-state
var state = (
    await account.GetMarketStateAsync(new GetMarketStateRequest { Instrument = btcPerp })
).State;
switch (state.StateCase)
{
    case MarketState.StateOneofCase.Derivative:
        var collateral = state.Derivative.Collateral;
        Console.WriteLine($"can open with {collateral.Available} {collateral.ValueAsset}");
        break;
    case MarketState.StateOneofCase.Spot:
        var (inBase, inQuote) = (state.Spot.Base.Available, state.Spot.Quote.Available);
        Console.WriteLine($"holds {inBase} base and {inQuote} quote");
        break;
}

// endregion
Debug.Assert(state.Derivative.Position.LongSide.Size == "2");

// The position is closed again: a host can refuse to change a market's settings while it has one.
var sold = await MarketOrder(OrderSide.Sell, reduceOnly: true);
var open = await account.ListOpenPositionsAsync(new ListOpenPositionsRequest());
Debug.Assert(open.Items.Count == 0);

// region leverage-and-position-mode
var setting = (
    await account.SetMarketLeverageAsync(
        new SetMarketLeverageRequest { Instrument = btcPerp, Leverage = "5" }
    )
).LeverageSetting;
if (setting.SettingCase == MarketLeverageSetting.SettingOneofCase.Enabled)
    Console.WriteLine($"leverage {setting.Enabled.Leverage}");

var mode = (
    await account.SetMarketPositionModeAsync(
        new SetMarketPositionModeRequest { Instrument = btcPerp, Mode = PositionMode.Netting }
    )
).Mode;

// endregion
Debug.Assert(setting.Enabled.Leverage == "5" && mode == PositionMode.Netting);

// region closed-orders
var since = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddMinutes(-65));
var closedOrdersRequest = new ListClosedOrdersRequest
{
    ByInstrumentAfter = new ListClosedOrdersRequest.Types.ByInstrumentAfter
    {
        Instrument = btcPerp,
        After = since,
    },
};
var closedOrders = Pages(async () =>
{
    var page = await account.ListClosedOrdersAsync(closedOrdersRequest);
    closedOrdersRequest.Cursor = page.NextCursor;
    return (page.Items, page.HasNextCursor);
});
var closed = await closedOrders.ToDictionaryAsync(order => order.Id);

// endregion
Debug.Assert(closed.Keys.ToHashSet().SetEquals([bought.Id, sold.Id]));

// region fills
var fillsRequest = new ListFillsRequest
{
    ByOrderId = new ListFillsRequest.Types.ByOrderId { OrderId = "1234" },
};
var fills = Pages(async () =>
{
    var page = await account.ListFillsAsync(fillsRequest);
    fillsRequest.Cursor = page.NextCursor;
    return (page.Items, page.HasNextCursor);
});
await foreach (var fill in fills)
{
    var paid = string.Join(", ", fill.Fees.Select(fee => $"{fee.Value} {fee.Asset}"));
    Console.WriteLine($"{fill.Price} {fill.Size} {paid}");
}

// endregion
var ofTheBuy = await account.ListFillsAsync(
    new ListFillsRequest
    {
        ByOrderId = new ListFillsRequest.Types.ByOrderId { OrderId = bought.Id },
    }
);
Debug.Assert(ofTheBuy.Items.Single().Size == "2");

// region every-fill
var everyFill = new ListFillsRequest { Global = new ListFillsRequest.Types.Global() };

// endregion
var filled = Pages(async () =>
{
    var page = await account.ListFillsAsync(everyFill);
    everyFill.Cursor = page.NextCursor;
    return (page.Items, page.HasNextCursor);
});
var filledOrders = await filled.Select(fill => fill.OrderId).ToHashSetAsync();
Debug.Assert(filledOrders.IsSupersetOf(closed.Keys));

// region transactions
var fees = new Dictionary<string, decimal>(); // by asset
var transactionsRequest = new ListTransactionsRequest();
var transactions = Pages(async () =>
{
    var page = await account.ListTransactionsAsync(transactionsRequest);
    transactionsRequest.Cursor = page.NextCursor;
    return (page.Items, page.HasNextCursor);
});
await foreach (var posting in transactions)
{
    var (asset, value) = (posting.Amount.Asset, posting.Amount.Value);
    if (posting.Type == TransactionType.TradingFee)
        fees[asset] = fees.GetValueOrDefault(asset) + Parse(value);
}

// endregion
Debug.Assert(fees["USDT"] < 0);
Console.WriteLine($"fees {string.Join(", ", fees)}");
