"""The gateway quickstart: list a gateway's hosts and venues, read an order book with no key, then
call an exchange account and a paper account.

Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper.

    pip install plurex
    python quickstart_gateway.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.account_service_pb2 import ListWalletsRequest
from plurex.execution.hosts.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.host_service_pb2 import ListHostsRequest
from plurex.execution.venues.v1.venue_service_pb2 import GetOrderBookL2Request, ListVenuesRequest

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion

# region list
for host in gateway.hosts.ListHosts(ListHostsRequest()).items:
    print("host", host.id, "provider", host.provider_id, "venues", list(host.venue_ids))

for venue in gateway.venues.ListVenues(ListVenuesRequest()).items:
    print("venue", venue.id, "takes a credential:", venue.HasField("credential"))
# endregion

# region order-book
btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())

book = gateway.venues.GetOrderBookL2(
    GetOrderBookL2Request(venue_id="bybit", instrument=btc_perp)
).order_book
print("best bid", book.bids[0].price, "best ask", book.asks[0].price)
# endregion

# region account
bybit = Credential(
    provider_id="bybit",
    api_key=Credential.ApiKey(
        key=os.environ["BYBIT_API_KEY"], secret=os.environ["BYBIT_API_SECRET"]
    ),
)
account = gateway.account(bybit)

for wallet in account.ListWallets(ListWalletsRequest()).items:
    print(wallet.asset, wallet.total, wallet.available)
# endregion

# region paper
paper = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)
wallets = gateway.account(paper).ListWallets(ListWalletsRequest()).items
# endregion

assert wallets
channel.close()
