"""Build instruments, find a host's markets by instrument, and read what a size means.

Start a gateway first. This example needs no API key, because reading a host's markets needs none.

    pip install plurex
    python instruments.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.common_pb2 import ContractType, Instrument, InstrumentType
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest, ListMarketsRequest

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion

# region build
spot = Instrument(base="BTC", quote="USDT", spot=Instrument.Spot())
perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())
inverse_perp = Instrument(base="BTC", quote="USD", perp_inv=Instrument.PerpInv())
future = Instrument(base="BTC", quote="USDT", future=Instrument.Future(expiry="2027-03-26"))
inverse_future = Instrument(
    base="BTC", quote="USD", future_inv=Instrument.FutureInv(expiry="2027-03-26")
)
# endregion

# region type
kind = perp.WhichOneof("type")  # "perp"
# endregion
assert kind == "perp"
assert [each.WhichOneof("type") for each in (spot, inverse_perp, future, inverse_future)] == [
    "spot",
    "perp_inv",
    "future",
    "future_inv",
]

# region find
page = gateway.hosts.ListMarkets(
    ListMarketsRequest(host_id="bybit", quote="USDT", types=[InstrumentType.INSTRUMENT_TYPE_PERP])
)
for market in page.items:
    print(market.instrument.base, market.instrument.quote, market.symbol)
# endregion
assert [market.instrument for market in page.items] == [perp]

# region contract-details
market = gateway.hosts.GetMarket(GetMarketRequest(host_id="bybit", instrument=inverse_perp)).market
details = market.contract_details
print(
    ContractType.Name(details.contract_type),
    details.contract_size,
    details.contract_size_asset,
    "settles in",
    details.settlement_asset,
)
# endregion
assert details.contract_type == ContractType.CONTRACT_TYPE_INVERSE
channel.close()
