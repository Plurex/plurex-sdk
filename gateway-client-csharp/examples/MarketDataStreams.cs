// Follow a venue's trades and candles, then keep an order book from its stream.
//
// It runs until it is stopped: it keeps the book for as long as it is left to, and opens the stream
// again when it ends.
//
// Start a gateway that has a venue's plugin first. This example needs no API key, because the venue
// bybit takes none.
//
//     dotnet run MarketDataStreams.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using System.Globalization;
using Google.Protobuf.Collections;
using Grpc.Core;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Venues.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);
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

// The page shows the order book first. It is last here, because it never ends: each of the two
// streams before it is left once it has had an update.

// region trades
var recent = new List<Trade>(); // the market's recent trades, oldest first

using var trades = gateway.Venues.SubscribeToTrades(
    new SubscribeToTradesRequest { VenueId = "bybit", Instruments = { btcPerp } }
);
await foreach (var message in trades.ResponseStream.ReadAllAsync())
{
    switch (message.MessageCase)
    {
        // The recent trades: they replace what was held.
        case SubscribeToTradesResponse.MessageOneofCase.Reset:
            recent = [.. message.Reset.Trades_];
            break;
        // New trades: add each one not already held.
        case SubscribeToTradesResponse.MessageOneofCase.Update:
            var held = recent.Where(trade => trade.HasId).Select(trade => trade.Id).ToHashSet();
            recent.AddRange(message.Update.Trades_.Where(trade => !held.Contains(trade.Id)));
            break;
    }
    // endregion
    if (message.MessageCase == SubscribeToTradesResponse.MessageOneofCase.Update)
        break;
    // region trades
}

// endregion
trades.Dispose();
Debug.Assert(recent.Count > 1 && recent.DistinctBy(trade => trade.Id).Count() == recent.Count);
Console.WriteLine($"trades {recent.Count}");

// region candles
var candles = new List<Candle>(); // oldest first: the last is the one now forming

using var minutes = gateway.Venues.SubscribeToCandles(
    new SubscribeToCandlesRequest
    {
        VenueId = "bybit",
        Instruments = { btcPerp },
        PriceKind = PriceKind.Traded,
        // One of the market's SupportedSubscribeIntervals.
        Interval = CandleInterval.Minute1,
    }
);
await foreach (var message in minutes.ResponseStream.ReadAllAsync())
{
    switch (message.MessageCase)
    {
        // The recent candles: they replace what was held.
        case SubscribeToCandlesResponse.MessageOneofCase.Reset:
            candles = [.. message.Reset.Candles_];
            break;
        case SubscribeToCandlesResponse.MessageOneofCase.Update:
            foreach (var candle in message.Update.Candles_)
            {
                if (candles.Count > 0 && candles[^1].StartAt.Equals(candle.StartAt))
                    candles[^1] = candle; // the candle now forming, changed
                else
                    candles.Add(candle); // the next one: the one before it is complete
            }
            break;
    }
    // endregion
    if (message.MessageCase == SubscribeToCandlesResponse.MessageOneofCase.Update)
        break;
    // region candles
}

// endregion
minutes.Dispose();
var starts = candles.Select(candle => candle.StartAt).ToList();
Debug.Assert(starts.Count > 0 && starts.SequenceEqual(starts.Distinct().Order()));
Console.WriteLine($"candles {candles.Count}");

var book = (
    await gateway.Venues.GetOrderBookL2Async(
        new GetOrderBookL2Request { VenueId = "bybit", Instrument = btcPerp }
    )
).OrderBook;

// region behind
var behind = DateTimeOffset.UtcNow - book.ReceivedAt.ToDateTimeOffset(); // by your clock

// endregion
Debug.Assert(behind.Duration() < TimeSpan.FromMinutes(1));

// region order-book
var request = new SubscribeToOrderBookL2sRequest { VenueId = "bybit", Instruments = { btcPerp } };

// The total size at each price, the lowest price first.
SortedDictionary<decimal, decimal> bids = [],
    asks = [];

static void Apply(SortedDictionary<decimal, decimal> side, RepeatedField<OrderBookLevel> levels)
{
    foreach (var level in levels)
    {
        if (Parse(level.Size) == 0)
            side.Remove(Parse(level.Price));
        else
            side[Parse(level.Price)] = Parse(level.Size);
    }
}

// The first of a side's prices, where the side has any.
static string Best(IEnumerable<decimal> prices) => prices.Any() ? $"{prices.First()}" : "none";

// Statuses that opening the stream again does not change.
StatusCode[] final =
[
    StatusCode.InvalidArgument,
    StatusCode.Unimplemented,
    StatusCode.Unauthenticated,
    StatusCode.NotFound,
];

while (true)
{
    try
    {
        using var stream = gateway.Venues.SubscribeToOrderBookL2s(request);
        await foreach (var message in stream.ResponseStream.ReadAllAsync())
        {
            var change = message.MessageCase switch
            {
                SubscribeToOrderBookL2sResponse.MessageOneofCase.Reset => message.Reset,
                SubscribeToOrderBookL2sResponse.MessageOneofCase.Update => message.Update,
                _ => null,
            };
            if (change is null)
                continue;
            if (message.Reset is not null) // the whole book: drop what was held
            {
                bids.Clear();
                asks.Clear();
            }
            Apply(bids, change.Bids);
            Apply(asks, change.Asks);
            Console.WriteLine(
                $"{message.MessageCase} bid {Best(bids.Keys.Reverse())} ask {Best(asks.Keys)}"
            );
        }
    }
    catch (RpcException ended) when (!final.Contains(ended.StatusCode))
    {
        await Task.Delay(TimeSpan.FromSeconds(1)); // then open another, which starts with a reset
    }
}
// endregion
