// Read a venue's markets, and their books, prices, funding and candles.
//
// Start a gateway that has a venue's plugin first. This example needs no API key, because the venue
// bybit takes none.
//
//     dotnet run MarketData.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using System.Globalization;
using Google.Protobuf.WellKnownTypes;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Venues.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// A decimal is text, written with a point whatever the language of the machine.
static decimal Parse(string text) =>
    decimal.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture);

// endregion

// region venues-and-markets
async IAsyncEnumerable<Venue> AllVenues()
{
    var request = new ListVenuesRequest();
    while (true)
    {
        var page = await gateway.Venues.ListVenuesAsync(request);
        foreach (var venue in page.Items)
            yield return venue;
        if (!page.HasNextCursor)
            yield break;
        request.Cursor = page.NextCursor;
    }
}

await foreach (var venue in AllVenues())
    Console.WriteLine(
        $"{venue.Id} {string.Join(" ", venue.StreamGroups.Select(group => group.Id))}"
    );

var perps = new ListMarketsRequest
{
    VenueId = "bybit",
    Quote = "USDT",
    Types_ = { InstrumentType.Perp },
};
while (true)
{
    var page = await gateway.Venues.ListMarketsAsync(perps);
    foreach (var each in page.Items)
        Console.WriteLine($"{each.Symbol} {each.Status.StatusCase}");
    if (!page.HasNextCursor)
        break;
    perps.Cursor = page.NextCursor;
}

// endregion

// region check
var btcSpot = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Spot = new Instrument.Types.Spot(),
};
var market = (
    await gateway.Venues.GetMarketAsync(
        new GetMarketRequest { VenueId = "bybit", Instrument = btcSpot }
    )
).Market;
var data = market.Data;

Console.WriteLine(data.OrderBookL2 is { HasGetSource: true });
Console.WriteLine(data.Prices.Index is not null);
Console.WriteLine(data.OrderBookL1.SubscribeSource);

// endregion
Debug.Assert(market.Status.StatusCase == MarketStatus.StatusOneofCase.Trading);

// region reads
var btcPerp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};

var book = (
    await gateway.Venues.GetOrderBookL2Async(
        new GetOrderBookL2Request { VenueId = "bybit", Instrument = btcPerp }
    )
).OrderBook;
Console.WriteLine(
    $"best bid {book.Bids[0].Price} best ask {book.Asks[0].Price} levels {book.Bids.Count}"
);

var mark = (
    await gateway.Venues.GetPriceAsync(
        new GetPriceRequest
        {
            VenueId = "bybit",
            Instrument = btcPerp,
            Kind = PriceKind.Mark,
        }
    )
).Price;
if (mark.HasPrice_)
    Console.WriteLine($"mark {mark.Price_} observed {mark.ObservedAt.ToDateTimeOffset():O}");

// endregion
Debug.Assert(Parse(book.Bids[0].Price) < Parse(book.Asks[0].Price));
Debug.Assert(mark.HasPrice_);

var read = 0;

// region funding
await foreach (var venue in AllVenues())
{
    var perp = await gateway.Venues.GetMarketAsync(
        new GetMarketRequest { VenueId = venue.Id, Instrument = btcPerp }
    );
    var interval = perp.Market.FundingTerms?.Interval;
    var funding = (
        await gateway.Venues.GetIndicativeFundingAsync(
            new GetIndicativeFundingRequest { VenueId = venue.Id, Instrument = btcPerp }
        )
    ).Funding;
    if (funding.HasRate && interval is not null)
    {
        var perDay = Parse(funding.Rate) * 86400 / interval.Seconds;
        Console.WriteLine(
            $"{venue.Id} {funding.Rate} every {interval.Seconds / 3600} h = {perDay} a day"
        );
        // endregion
        read++;
        // region funding
    }
}

// endregion
Debug.Assert(read > 0);

// region candles
var before = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddHours(-1));
var candles = await gateway.Venues.ListCandlesAsync(
    new ListCandlesRequest
    {
        VenueId = "bybit",
        PriceKind = PriceKind.Traded,
        Interval = CandleInterval.Hour1,
        ByInstrumentBefore = new ListCandlesRequest.Types.ByInstrumentBefore
        {
            Instrument = btcPerp,
            Before = before,
        },
    }
);
foreach (var candle in candles.Items.Take(3))
    Console.WriteLine(
        $"{candle.StartAt.ToDateTimeOffset():O} "
            + $"{candle.Open} {candle.High} {candle.Low} {candle.Close}"
    );

// endregion
Debug.Assert(candles.Items.Count > 0 && candles.Items[0].EndAt <= before);
