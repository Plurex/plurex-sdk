"""First calls to a gateway: list its hosts and venues, and read the error of a call that fails.

Start a gateway first. This example needs no API key, because listing hosts and venues needs none.

    pip install plurex
    python first_calls.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

import os

import grpc

from plurex import ErrorCodes, GatewayClient, error_detail
from plurex.common.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest, ListHostsRequest
from plurex.execution.venues.v1.venue_service_pb2 import ListVenuesRequest

address = os.environ.get("PLUREX_GATEWAY", "localhost:7070")

# The gateway runs on your own machine and does not use TLS there, so the channel is insecure.
with grpc.insecure_channel(address) as channel:
    gateway = GatewayClient(channel)

    # A host is an exchange or a broker that holds accounts and executes their orders.
    # A list comes in pages. A page that is not the last has a cursor. Ask again with that cursor
    # for the next page, until a page has none.
    hosts = []
    request = ListHostsRequest()
    while True:
        page = gateway.hosts.ListHosts(request)
        hosts.extend(page.items)
        if not page.HasField("next_cursor"):
            break
        request = ListHostsRequest(cursor=page.next_cursor)

    print("Hosts:")
    for host in hosts:
        # A provider is the company or service an API key is held with.
        # provider_id names the provider whose API keys work on this host.
        print(f"  {host.id} (takes the API keys of {host.provider_id})")

    # A venue is where a market trades and its price forms. You read market data from it.
    print("Venues:")
    for venue in gateway.venues.ListVenues(ListVenuesRequest()).items:
        print(f"  {venue.id}")

    # A call that fails raises grpc.RpcError. The gateway puts an error in it, with a code your
    # program can act on and a message for a person to read.
    try:
        gateway.hosts.GetMarket(
            GetMarketRequest(
                host_id="bybit",
                instrument=Instrument(base="NOSUCHCOIN", quote="USDT", spot=Instrument.Spot()),
            )
        )
    except grpc.RpcError as failed:
        error = error_detail(failed)
        if error is None:
            # No error came with the failure, for example because the gateway is not running.
            raise
        print(f"Reading NOSUCHCOIN-USDT on bybit failed: {error.code}: {error.message}")
        if error.code == ErrorCodes.NOT_FOUND:
            print("The host has no such market.")
