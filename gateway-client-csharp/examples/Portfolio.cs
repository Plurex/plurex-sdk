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
#:property PublishAot=false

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
static decimal Parse(string text) =>
    decimal.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture);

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
// Every item of a paged listing. The call reads one page, from a cursor or from the start, and
// answers with its items and the next cursor, which is null after the last page.
static async IAsyncEnumerable<T> Pages<T>(
    Func<string?, Task<(RepeatedField<T> Items, string? Next)>> call
)
{
    string? from = null;
    do
    {
        (var items, from) = await call(from);
        foreach (var item in items)
            yield return item;
    } while (from is not null);
}

// endregion

var assets = new List<string>();

// region wallets
var wallets = Pages(async from =>
{
    var request = new ListWalletsRequest();
    if (from is not null)
        request.Cursor = from;
    var page = await account.ListWalletsAsync(request);
    return (page.Items, page.HasNextCursor ? page.NextCursor : null);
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
var positions = Pages(async from =>
{
    var request = new ListOpenPositionsRequest();
    if (from is not null)
        request.Cursor = from;
    var page = await account.ListOpenPositionsAsync(request);
    return (page.Items, page.HasNextCursor ? page.NextCursor : null);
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
var margins = Pages(async from =>
{
    var request = new ListMarginStatesRequest();
    if (from is not null)
        request.Cursor = from;
    var page = await account.ListMarginStatesAsync(request);
    return (page.Items, page.HasNextCursor ? page.NextCursor : null);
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
var closedOrders = Pages(async from =>
{
    var request = new ListClosedOrdersRequest
    {
        ByInstrumentAfter = new ListClosedOrdersRequest.Types.ByInstrumentAfter
        {
            Instrument = btcPerp,
            After = since,
        },
    };
    if (from is not null)
        request.Cursor = from;
    var page = await account.ListClosedOrdersAsync(request);
    return (page.Items, page.HasNextCursor ? page.NextCursor : null);
});
var closed = await closedOrders.ToDictionaryAsync(order => order.Id);

// endregion
Debug.Assert(closed.Keys.ToHashSet().SetEquals([bought.Id, sold.Id]));

// region fills
var fills = Pages(async from =>
{
    var request = new ListFillsRequest
    {
        ByOrderId = new ListFillsRequest.Types.ByOrderId { OrderId = "1234" },
    };
    if (from is not null)
        request.Cursor = from;
    var page = await account.ListFillsAsync(request);
    return (page.Items, page.HasNextCursor ? page.NextCursor : null);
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
var filled = Pages(async from =>
{
    if (from is not null)
        everyFill.Cursor = from;
    var page = await account.ListFillsAsync(everyFill);
    return (page.Items, page.HasNextCursor ? page.NextCursor : null);
});
var filledOrders = await filled.Select(fill => fill.OrderId).ToHashSetAsync();
Debug.Assert(filledOrders.IsSupersetOf(closed.Keys));

// region transactions
var fees = new Dictionary<string, decimal>(); // by asset
var transactions = Pages(async from =>
{
    var request = new ListTransactionsRequest();
    if (from is not null)
        request.Cursor = from;
    var page = await account.ListTransactionsAsync(request);
    return (page.Items, page.HasNextCursor ? page.NextCursor : null);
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
