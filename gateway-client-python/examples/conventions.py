"""The conventions of the contract, each on a real message: optional fields, enums, variants,
decimals, times and paging.

Start a gateway that has the paper plugin first, and put a paper account's API key in the
environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
bybit-paper. It reads the account and places no order.

    pip install plurex
    python conventions.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import datetime
import os
from decimal import Decimal

import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.account_service_pb2 import (
    GetOrderRequest,
    ListClosedOrdersRequest,
    ListFillsRequest,
    ListOpenOrdersRequest,
    SubscribeToOrdersRequest,
)
from plurex.execution.hosts.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.host_service_pb2 import ListMarketsRequest
from plurex.execution.hosts.v1.orders_pb2 import OrderState

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)

credential = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)
account = gateway.account(credential)
btc_spot = Instrument(base="BTC", quote="USDT", spot=Instrument.Spot())
# endregion

closed = account.ListClosedOrders(
    ListClosedOrdersRequest(by_instrument=ListClosedOrdersRequest.ByInstrument(instrument=btc_spot))
).items
for order in closed:
    # region optional
    if order.HasField("average_price"):
        average = Decimal(order.average_price)
        print(order.id, "traded at", average)
    # endregion

    # region enums
    if order.state == OrderState.ORDER_STATE_FILLED:
        print(order.id, "is filled")
    elif order.state not in (OrderState.ORDER_STATE_PENDING, OrderState.ORDER_STATE_LIVE):
        print(order.id, "is closed, or in a state this client does not know")
    # endregion

orders = {}
stream = account.SubscribeToOrders(SubscribeToOrdersRequest())
message = next(stream)
stream.cancel()
# region variants
match message.WhichOneof("message"):
    case "reset":
        orders = {order.id: order for order in message.reset.orders}
    case "update":
        orders[message.update.order.id] = message.update.order
    case None:
        pass  # a variant this client does not know
# endregion
assert message.WhichOneof("message") == "reset"  # a stream of orders starts with a reset

# region request-variant
request = GetOrderRequest(
    by_client_order_id=GetOrderRequest.ByClientOrderId(client_order_id="my-order-1")
)
# endregion
assert request.WhichOneof("query") == "by_client_order_id"

# `global` is a Python keyword, so the variant of that name is passed in a dictionary, and read
# with getattr.
request = ListOpenOrdersRequest(**{"global": ListOpenOrdersRequest.Global()})
assert request.WhichOneof("query") == "global" and getattr(request, "global") is not None
account.ListOpenOrders(request)

fills = account.ListFills(
    ListFillsRequest(by_instrument=ListFillsRequest.ByInstrument(instrument=btc_spot))
).items
for fill in fills:
    # region decimals
    notional = Decimal(fill.price) * Decimal(fill.size)
    # endregion
    executed_at = fill.executed_at.ToDatetime(tzinfo=datetime.UTC)
    print(fill.order_id, "traded", notional, "at", executed_at)

# region paging
request = ListMarketsRequest(host_id="bybit")
while True:
    page = gateway.hosts.ListMarkets(request)
    for market in page.items:
        print(market.symbol)
    if not page.HasField("next_cursor"):
        break
    request.cursor = page.next_cursor
# endregion

channel.close()
