"""The paper quickstart: submit a paper order, read it back and cancel it.

Put a paper account's API key in the environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The
account is on the paper host bybit-paper and has funds.

    pip install plurex
    python quickstart_paper.py

It calls Plurex Cloud at app.plurex.io:443, and needs no gateway. To call a gateway that has the
paper plugin instead, set PLUREX_GATEWAY to its address.
"""

# region setup
import os
from decimal import Decimal

import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.account_service_pb2 import (
    CancelOrderRequest,
    GetOrderRequest,
    SubmitOrderRequest,
)
from plurex.execution.hosts.v1.common_pb2 import Instrument, OrderSide
from plurex.execution.hosts.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest, ListHostsRequest
from plurex.execution.hosts.v1.orders_pb2 import LimitOrderTif, NewOrder, OrderState

# endregion

if "PLUREX_GATEWAY" in os.environ:  # set where the examples are checked, to call a gateway instead
    channel = grpc.insecure_channel(os.environ["PLUREX_GATEWAY"])
else:
    # region connect
    channel = grpc.secure_channel("app.plurex.io:443", grpc.ssl_channel_credentials())
    # endregion

# region connect
client = GatewayClient(channel)

for host in client.hosts.ListHosts(ListHostsRequest()).items:
    print(host.id, "models", host.paper.model_host_id, "provider", host.provider_id)
# endregion

# region rules
btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())

market = client.hosts.GetMarket(GetMarketRequest(host_id="bybit-paper", instrument=btc_perp)).market
limit = market.order_types.limit

print("status", market.status.WhichOneof("status"))
print("tick", limit.price.increment, "size step", limit.size.increment, "min size", limit.size.min)
# endregion
assert market.status.WhichOneof("status") == "open"

# region submit
credential = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)
account = client.account(credential)

tick = Decimal(limit.price.increment)
price = Decimal("50000") // tick * tick

order = account.SubmitOrder(
    SubmitOrderRequest(
        order=NewOrder(
            instrument=btc_perp,
            side=OrderSide.ORDER_SIDE_BUY,
            reduce_only=False,
            limit=NewOrder.Limit(
                size=limit.size.min or limit.size.increment,
                price=str(price),
                time_in_force=LimitOrderTif.LIMIT_ORDER_TIF_GTC,
                post_only=False,
            ),
        )
    )
).order

print("submitted", order.id, OrderState.Name(order.state))
# endregion

# region read-and-cancel
read = account.GetOrder(GetOrderRequest(by_id=GetOrderRequest.ById(order_id=order.id))).order
print("read", read.id, OrderState.Name(read.state), read.limit.price)

account.CancelOrder(CancelOrderRequest(by_id=CancelOrderRequest.ById(order_id=read.id)))
# endregion

assert read.id == order.id and Decimal(read.limit.price) == price
closed = account.GetOrder(GetOrderRequest(by_id=GetOrderRequest.ById(order_id=order.id))).order
assert closed.state == OrderState.ORDER_STATE_CANCELLED
channel.close()
