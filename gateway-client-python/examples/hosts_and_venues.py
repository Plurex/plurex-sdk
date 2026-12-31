"""Find the venue a host's market trades on, and read both statuses.

Start a gateway that has a host's plugin and its venue's first. This example needs no API key,
because reading hosts, venues and their markets needs none.

    pip install plurex
    python hosts_and_venues.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import GatewayClient
from plurex.common.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest
from plurex.execution.venues.v1.venue_service_pb2 import (
    GetMarketRequest as GetVenueMarketRequest,
)

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion

# region venue-of-market
btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())

# The host's market: how it is traded, and the venue it trades on.
host_market = gateway.hosts.GetMarket(GetMarketRequest(host_id="bybit", instrument=btc_perp)).market

# The same instrument on that venue, which is where you read its market data.
venue_market = gateway.venues.GetMarket(
    GetVenueMarketRequest(venue_id=host_market.venue_id, instrument=btc_perp)
).market
# endregion
assert venue_market.instrument == host_market.instrument

# region statuses
takes_orders = host_market.status.WhichOneof("status") == "open"
is_trading = venue_market.status.WhichOneof("status") == "trading"
# endregion
assert takes_orders and is_trading
channel.close()
