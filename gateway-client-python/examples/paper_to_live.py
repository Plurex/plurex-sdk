"""From paper to live: the address, the host ID and the credential are all that a program changes.

Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper. It
reads both accounts and places no order.

    pip install plurex
    python paper_to_live.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.account_service_pb2 import ListWalletsRequest
from plurex.execution.hosts.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest

# endregion


def read(channel, host_id, credential):
    """Reads a market of the host and the account's wallets, as a program does on either host."""
    gateway = GatewayClient(channel)
    btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())
    gateway.hosts.GetMarket(GetMarketRequest(host_id=host_id, instrument=btc_perp))
    return gateway.account(credential).ListWallets(ListWalletsRequest()).items


# region swap
# Paper
channel = grpc.secure_channel("app.plurex.io:443", grpc.ssl_channel_credentials())
host_id = "bybit-paper"
credential = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)
# endregion

# A channel connects at its first call, so nothing was sent to Plurex Cloud. The paper account is
# read through the gateway, which is the other address the page gives for it.
channel.close()
with grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070")) as through_gateway:
    assert read(through_gateway, host_id, credential)

# region swap
# Live
channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
host_id = "bybit"
credential = Credential(
    provider_id="bybit",
    api_key=Credential.ApiKey(
        key=os.environ["BYBIT_API_KEY"], secret=os.environ["BYBIT_API_SECRET"]
    ),
)
# endregion

assert read(channel, host_id, credential)
channel.close()
