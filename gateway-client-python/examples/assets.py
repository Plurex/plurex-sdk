"""Find which asset a host's name stands for, and the name another host uses for that asset.

A host gives every asset under its own name. Start a gateway that has the asset catalogue's plugin
first: the image `-all` holds it. This example needs no API key.

    pip install plurex
    python assets.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import GatewayClient
from plurex.assets.v1.asset_service_pb2 import (
    FindAssetRequest,
    FindNameRequest,
    ListAssetsRequest,
)
from plurex.assets.v1.assets_pb2 import MARKET_KIND_PERPETUAL

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion

# region find-asset
# Bybit calls Raydium RAYDIUM. The catalogue's identifier for it is RAY.
found = gateway.assets.FindAsset(FindAssetRequest(host_id="bybit", name="RAYDIUM"))
asset = found.asset
print(asset.id)
# endregion
assert asset.id == "RAY"

# region find-name
# The name another host uses for the same asset, in a perpetual.
answer = gateway.assets.FindName(
    FindNameRequest(host_id="bybit-paper", asset_id=asset.id, kind=MARKET_KIND_PERPETUAL)
)
if answer.HasField("name"):
    print(answer.name)
# endregion
assert answer.name == "RAYDIUM"

# region no-asset
# 1000PEPE is a unit that a perpetual is quoted in, so the catalogue has no asset for it.
unit = gateway.assets.FindAsset(FindAssetRequest(host_id="bybit", name="1000PEPE"))
if not unit.HasField("asset"):
    print("1000PEPE has no asset")
# endregion
assert not unit.HasField("asset")

# region list-assets
count = 0
request = ListAssetsRequest()
while True:
    page = gateway.assets.ListAssets(request)
    count += len(page.items)
    if not page.HasField("next_cursor"):
        break
    request.cursor = page.next_cursor
print(count, "assets")
# endregion
assert count > 500
channel.close()
