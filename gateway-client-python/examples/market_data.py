"""Read a venue's markets, and their books, prices, funding and candles.

Start a gateway that has a venue's plugin first. This example needs no API key, because the venue
bybit takes none.

    pip install plurex
    python market_data.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os
from datetime import UTC, datetime, timedelta
from decimal import Decimal

import grpc
from google.protobuf.timestamp_pb2 import Timestamp

from plurex import GatewayClient
from plurex.execution.hosts.v1.common_pb2 import Instrument, InstrumentType
from plurex.execution.venues.v1.data_pb2 import CandleInterval, PriceKind
from plurex.execution.venues.v1.markets_pb2 import DataSource
from plurex.execution.venues.v1.venue_service_pb2 import (
    GetIndicativeFundingRequest,
    GetMarketRequest,
    GetOrderBookL2Request,
    GetPriceRequest,
    ListCandlesRequest,
    ListMarketsRequest,
    ListVenuesRequest,
)

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion


# region venues-and-markets
def pages(call, request):
    """Every item of a paged listing."""
    while True:
        page = call(request)
        yield from page.items
        if not page.HasField("next_cursor"):
            return
        request.cursor = page.next_cursor


for venue in pages(gateway.venues.ListVenues, ListVenuesRequest()):
    print(venue.id, [group.id for group in venue.stream_groups])

request = ListMarketsRequest(
    venue_id="bybit", quote="USDT", types=[InstrumentType.INSTRUMENT_TYPE_PERP]
)
for market in pages(gateway.venues.ListMarkets, request):
    print(market.symbol, market.status.WhichOneof("status"))
# endregion

# region check
btc_spot = Instrument(base="BTC", quote="USDT", spot=Instrument.Spot())
market = gateway.venues.GetMarket(GetMarketRequest(venue_id="bybit", instrument=btc_spot)).market
data = market.data

print(data.HasField("order_book_l2") and data.order_book_l2.HasField("get_source"))
print(data.prices.HasField("index"))
print(DataSource.Name(data.order_book_l1.subscribe_source))
# endregion
assert market.status.WhichOneof("status") == "trading"

# region reads
btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())
at = dict(venue_id="bybit", instrument=btc_perp)

book = gateway.venues.GetOrderBookL2(GetOrderBookL2Request(**at)).order_book
print("best bid", book.bids[0].price, "best ask", book.asks[0].price, "levels", len(book.bids))

mark = gateway.venues.GetPrice(GetPriceRequest(kind=PriceKind.PRICE_KIND_MARK, **at)).price
if mark.HasField("price"):
    print("mark", mark.price, "observed", mark.observed_at.ToJsonString())
# endregion
assert Decimal(book.bids[0].price) < Decimal(book.asks[0].price)
assert mark.HasField("price")

# region funding
for venue in pages(gateway.venues.ListVenues, ListVenuesRequest()):
    at = dict(venue_id=venue.id, instrument=btc_perp)
    terms = gateway.venues.GetMarket(GetMarketRequest(**at)).market.funding_terms
    funding = gateway.venues.GetIndicativeFunding(GetIndicativeFundingRequest(**at)).funding
    if funding.HasField("rate") and terms.HasField("interval"):
        per_day = Decimal(funding.rate) * 86400 / terms.interval.seconds
        print(
            venue.id, funding.rate, "every", terms.interval.seconds // 3600, "h =", per_day, "a day"
        )
# endregion
assert funding.HasField("rate") and terms.HasField("interval")

# region candles
before = Timestamp()
before.FromDatetime(datetime.now(UTC) - timedelta(hours=1))
page = gateway.venues.ListCandles(
    ListCandlesRequest(
        venue_id="bybit",
        price_kind=PriceKind.PRICE_KIND_TRADED,
        interval=CandleInterval.CANDLE_INTERVAL_HOUR_1,
        by_instrument_before=ListCandlesRequest.ByInstrumentBefore(
            instrument=btc_perp, before=before
        ),
    )
)
for candle in page.items[:3]:
    print(candle.start_at.ToJsonString(), candle.open, candle.high, candle.low, candle.close)
# endregion
assert page.items and page.items[0].end_at.ToDatetime(UTC) <= before.ToDatetime(UTC)
channel.close()
