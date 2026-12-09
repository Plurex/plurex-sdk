"""Build a credential for an exchange account and for a paper account, call an account with one,
and choose what each venue is called with.

Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. It reads the exchange account and places no order.

    pip install plurex
    python credentials.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.account_service_pb2 import ListWalletsRequest
from plurex.execution.hosts.v1.credentials_pb2 import Credential
from plurex.execution.venues.v1.venue_service_pb2 import ListMarketsRequest, ListVenuesRequest

live = Credential(
    provider_id="bybit",
    api_key=Credential.ApiKey(
        key=os.environ["BYBIT_API_KEY"], secret=os.environ["BYBIT_API_SECRET"]
    ),
)
paper = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)

# Every call on this stub carries the credential.
account = gateway.account(live)
wallets = account.ListWallets(ListWalletsRequest()).items
# endregion
assert wallets
assert gateway.account(paper).ListWallets(ListWalletsRequest()).items

# region venues
keys = {"bybit": live}  # your credentials, by provider

readable = {}  # for each venue you can read, what you make its reads and streams on
for venue in gateway.venues.ListVenues(ListVenuesRequest()).items:
    if not venue.HasField("credential"):
        readable[venue.id] = gateway.venues
    elif venue.credential.provider_id in keys:
        readable[venue.id] = gateway.venues_with(keys[venue.credential.provider_id])
    elif not venue.credential.required:
        readable[venue.id] = gateway.venues
    # else: a venue you hold no key for
# endregion

assert readable["bybit"].ListMarkets(ListMarketsRequest(venue_id="bybit")).items
# A venue that takes no credential ignores one that is sent.
with_key = gateway.venues_with(live)
assert with_key.ListMarkets(ListMarketsRequest(venue_id="bybit")).items
channel.close()
