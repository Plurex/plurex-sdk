"""Follow a venue's trades and candles, then keep an order book from its stream.

It runs until it is stopped: it keeps the book for as long as it is left to, and opens the stream
again when it ends.

Start a gateway that has a venue's plugin first. This example needs no API key, because the venue
bybit takes none.

    pip install plurex
    python market_data_streams.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os
import time
from decimal import Decimal

import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.common_pb2 import Instrument
from plurex.execution.venues.v1.data_pb2 import CandleInterval, PriceKind
from plurex.execution.venues.v1.venue_service_pb2 import (
    GetOrderBookL2Request,
    SubscribeToCandlesRequest,
    SubscribeToOrderBookL2sRequest,
    SubscribeToTradesRequest,
)

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())
# endregion

# The page shows the order book first. It is last here, because it never ends: each of the two
# streams before it is left once it has had an update.

# region trades
recent = []  # the market's recent trades, oldest first

request = SubscribeToTradesRequest(venue_id="bybit", instruments=[btc_perp])
for message in gateway.venues.SubscribeToTrades(request):
    kind = message.WhichOneof("message")
    if kind == "reset":  # the recent trades: they replace what was held
        recent = list(message.reset.trades)
    elif kind == "update":  # new trades: add each one not already held
        held = {trade.id for trade in recent if trade.HasField("id")}
        recent += [trade for trade in message.update.trades if trade.id not in held]
    # endregion
    if kind == "update":
        break
ids = [trade.id for trade in recent]
assert len(ids) > 1 and len(set(ids)) == len(ids)
print("trades", len(recent), flush=True)

# region candles
candles = []  # oldest first: the last is the one now forming

request = SubscribeToCandlesRequest(
    venue_id="bybit",
    instruments=[btc_perp],
    price_kind=PriceKind.PRICE_KIND_TRADED,
    # One of the market's supported_subscribe_intervals.
    interval=CandleInterval.CANDLE_INTERVAL_MINUTE_1,
)
for message in gateway.venues.SubscribeToCandles(request):
    kind = message.WhichOneof("message")
    if kind == "reset":  # the recent candles: they replace what was held
        candles = list(message.reset.candles)
    elif kind == "update":
        for candle in message.update.candles:
            if candles and candles[-1].start_at == candle.start_at:
                candles[-1] = candle  # the candle now forming, changed
            else:
                candles.append(candle)  # the next one: the one before it is complete
    # endregion
    if kind == "update":
        break
starts = [candle.start_at.ToNanoseconds() for candle in candles]
assert starts and starts == sorted(set(starts))
print("candles", len(candles), flush=True)

book = gateway.venues.GetOrderBookL2(
    GetOrderBookL2Request(venue_id="bybit", instrument=btc_perp)
).order_book
# region behind
behind = time.time() - book.received_at.ToNanoseconds() / 1e9  # seconds, by your clock
# endregion
assert abs(behind) < 60

# region order-book
request = SubscribeToOrderBookL2sRequest(venue_id="bybit", instruments=[btc_perp])
bids, asks = {}, {}  # price -> total size at that price


def apply(side, levels):
    for level in levels:
        if Decimal(level.size) == 0:
            side.pop(Decimal(level.price), None)
        else:
            side[Decimal(level.price)] = Decimal(level.size)


# Statuses that opening the stream again does not change.
FINAL = {
    grpc.StatusCode.INVALID_ARGUMENT,
    grpc.StatusCode.UNIMPLEMENTED,
    grpc.StatusCode.UNAUTHENTICATED,
    grpc.StatusCode.NOT_FOUND,
}

while True:
    try:
        for message in gateway.venues.SubscribeToOrderBookL2s(request):
            kind = message.WhichOneof("message")
            if kind == "reset":  # the whole book: drop what was held
                bids.clear()
                asks.clear()
            if kind in ("reset", "update"):
                book = getattr(message, kind)
                apply(bids, book.bids)
                apply(asks, book.asks)
                print(kind, "bid", max(bids, default=None), "ask", min(asks, default=None))
    except grpc.RpcError as ended:
        if ended.code() in FINAL:
            raise
        time.sleep(1)  # then open another, which starts with a reset
# endregion
