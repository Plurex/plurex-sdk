"""Find the venue a host's market trades on, read both statuses, and list the paper hosts.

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
from plurex.execution.hosts.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest, ListHostsRequest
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

# That venue's market of the same instrument: where its data is read.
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

# region paper-hosts
request = ListHostsRequest()
while True:
    page = gateway.hosts.ListHosts(request)
    for host in page.items:
        if host.WhichOneof("kind") == "paper":
            print(host.id, "models", host.paper.model_host_id)
    if not page.HasField("next_cursor"):
        break
    request.cursor = page.next_cursor
# endregion
channel.close()
