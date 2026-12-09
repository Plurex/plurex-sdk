"""Compare a paper host with the host it models: their capabilities, and one market's order rules
and settings.

Start a gateway that has the paper plugin and the plugin of the exchange that the paper host
bybit-paper models. This example needs no API key, because reading hosts and markets needs none.

    pip install plurex
    python compare_hosts.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc
from google.protobuf.json_format import MessageToDict

from plurex import GatewayClient
from plurex.execution.hosts.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest, ListHostsRequest


def flat(message):
    """A message as {dotted field name: value}. A field that is false or absent is left out. Lists
    are sorted."""

    def walk(value, prefix):
        for name, inner in value.items():
            if isinstance(inner, dict):
                yield from walk(inner, f"{prefix}{name}.")
            else:
                yield prefix + name, sorted(inner) if isinstance(inner, list) else inner

    return dict(walk(MessageToDict(message, preserving_proto_field_name=True), ""))


def differences(on_paper, on_model):
    a, b = flat(on_paper), flat(on_model)
    return {
        name: (a.get(name), b.get(name))
        for name in sorted(a.keys() | b.keys())
        if a.get(name) != b.get(name)
    }


channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion

# region compare
hosts = {host.id: host for host in gateway.hosts.ListHosts(ListHostsRequest()).items}

paper = hosts["bybit-paper"]
model = hosts[paper.paper.model_host_id]

print("Capabilities")
for name, (on_paper, on_model) in differences(paper.capabilities, model.capabilities).items():
    print(f"  {name}: paper={on_paper} model={on_model}")

btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())
on_paper, on_model = (
    gateway.hosts.GetMarket(GetMarketRequest(host_id=host.id, instrument=btc_perp)).market
    for host in (paper, model)
)

print("Order rules and settings")
for name, (a, b) in differences(on_paper, on_model).items():
    print(f"  {name}: paper={a} model={b}")
# endregion

# Two hosts differ at least in their IDs, and a market differs from another market.
assert differences(paper, model)["id"] == ("bybit-paper", paper.paper.model_host_id)
btc_spot = Instrument(base="BTC", quote="USDT", spot=Instrument.Spot())
spot = gateway.hosts.GetMarket(GetMarketRequest(host_id=model.id, instrument=btc_spot)).market
assert "symbol" in differences(on_model, spot)
channel.close()
