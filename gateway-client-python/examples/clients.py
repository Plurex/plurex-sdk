"""The client's parts, one after another: a first call, a credential on a call, the error of a call
that fails, and an order submitted to a paper account.

Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper. It
submits one order to the paper account, and cancels it if the host accepts it.

    pip install plurex
    python clients.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import ErrorCodes, GatewayClient, error_detail
from plurex.common.v1.common_pb2 import Instrument, OrderSide
from plurex.common.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.account_service_pb2 import (
    CancelOrderRequest,
    ListWalletsRequest,
    SubmitOrderRequest,
)
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest, ListHostsRequest
from plurex.execution.hosts.v1.orders_pb2 import LimitOrderTif, NewOrder, OrderState

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion

# region first-call
for host in gateway.hosts.ListHosts(ListHostsRequest()).items:
    print(host.id)
# endregion

# region credential
credential = Credential(
    provider_id="bybit",
    api_key=Credential.ApiKey(
        key=os.environ["BYBIT_API_KEY"], secret=os.environ["BYBIT_API_SECRET"]
    ),
)

account = gateway.account(credential)
for wallet in account.ListWallets(ListWalletsRequest()).items:
    print(wallet.asset, wallet.available)
# endregion

found = None
# region read-error
try:
    gateway.hosts.GetMarket(
        GetMarketRequest(
            host_id="bybit",
            instrument=Instrument(base="NOSUCHCOIN", quote="USDT", spot=Instrument.Spot()),
        )
    )
except grpc.RpcError as failed:
    error = error_detail(failed)
    if error is not None and error.code == ErrorCodes.NOT_FOUND:
        print(error.message)
    else:
        raise
    # endregion
    found = error.code
assert found == ErrorCodes.NOT_FOUND

order = None
# region submit-order
paper = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)
paper_account = gateway.account(paper)

try:
    order = paper_account.SubmitOrder(
        SubmitOrderRequest(
            order=NewOrder(
                instrument=Instrument(base="BTC", quote="USDT", perp=Instrument.Perp()),
                side=OrderSide.ORDER_SIDE_BUY,
                reduce_only=False,
                limit=NewOrder.Limit(
                    size="0.001",
                    price="50000",
                    time_in_force=LimitOrderTif.LIMIT_ORDER_TIF_GTC,
                    post_only=False,
                ),
            )
        )
    ).order
    print(order.id, OrderState.Name(order.state))
except grpc.RpcError as refused:
    error = error_detail(refused)
    match error.code if error else None:
        case ErrorCodes.VALIDATION_FAILED:
            for issue in error.issues:
                print(f"{issue.path}: {issue.message}")
        case ErrorCodes.INSUFFICIENT_FUNDS:
            print("the account cannot fund the order")
        case _:
            print("refused:", refused.code(), refused.details())
# endregion

if order is not None:
    paper_account.CancelOrder(CancelOrderRequest(by_id=CancelOrderRequest.ById(order_id=order.id)))
channel.close()
