"""Read what a host, its market and the market's venue declare, and branch on it.

Start a gateway that has a host's plugin and its venue's first. This example needs no API key,
because reading capabilities needs none.

    pip install plurex
    python capabilities.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import GatewayClient
from plurex.common.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.account_service_pb2 import GetOrderRequest
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest, ListHostsRequest
from plurex.execution.venues.v1.markets_pb2 import DataSource
from plurex.execution.venues.v1.venue_service_pb2 import (
    GetMarketRequest as GetVenueMarketRequest,
)

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion

host = gateway.hosts.ListHosts(ListHostsRequest()).items[0]

# region branch
if host.id == "bybit":  # never: this breaks on the next exchange
    ...
if host.capabilities.get_order.supports_by_client_order_id:  # read, then branch
    ...
# endregion


# region find-by-client-order-id
def find_by_client_order_id(host, instrument, client_order_id):
    """The GetOrderRequest this host takes for a client order ID, or None where it takes none."""
    can = host.capabilities.get_order
    if can.supports_by_client_order_id:
        return GetOrderRequest(
            by_client_order_id=GetOrderRequest.ByClientOrderId(client_order_id=client_order_id)
        )
    if can.supports_by_client_order_id_for_instrument:
        return GetOrderRequest(
            by_client_order_id_for_instrument=GetOrderRequest.ByClientOrderIdForInstrument(
                instrument=instrument, client_order_id=client_order_id
            )
        )
    return None


# endregion

# region market-and-venue
btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())
host = gateway.hosts.ListHosts(ListHostsRequest()).items[0]

market = gateway.hosts.GetMarket(GetMarketRequest(host_id=host.id, instrument=btc_perp)).market

types = market.order_types
post_only = types.limit.options.supports_post_only
has_market_orders = types.HasField("market")
can_set_leverage = (
    host.capabilities.supports_set_market_leverage
    and market.setting_specs.HasField("leverage")
    and market.setting_specs.leverage.HasField("set_effect_scope")
)
always_lists_untraded = market.untraded_closed_orders_listed.HasField("always")

venue_market = gateway.venues.GetMarket(
    GetVenueMarketRequest(venue_id=market.venue_id, instrument=btc_perp)
).market

data = venue_market.data
streams_top_of_book = data.HasField("order_book_l1") and data.order_book_l1.HasField(
    "subscribe_source"
)
made_by_the_gateway = (
    streams_top_of_book and data.order_book_l1.subscribe_source == DataSource.DATA_SOURCE_EMULATED
)
has_mark_price = data.prices.HasField("mark") and data.prices.mark.HasField("get_source")
# endregion

# What the gateway's first host, its BTC perpetual and that market's venue declare.
found = find_by_client_order_id(host, btc_perp, "grid-buy-0041")
assert found.HasField("by_client_order_id")
assert post_only and has_market_orders and can_set_leverage and always_lists_untraded
assert streams_top_of_book and not made_by_the_gateway and has_mark_price
channel.close()
