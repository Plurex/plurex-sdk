"""Follow an account's orders and the postings to its balances on its two streams, reconciling
with a read when a stream opens. It runs until it is stopped.

Start a gateway that has the paper plugin first, and put a paper account's API key in the
environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
bybit-paper and has funds. The program places one small market order, so that both streams have
something to report.

    pip install plurex
    python account_streams.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os
import sys
import threading
import time

import grpc

from plurex import GatewayClient
from plurex.common.v1.common_pb2 import Instrument, OrderSide
from plurex.common.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.account_service_pb2 import (
    GetOrderRequest,
    ListTransactionsRequest,
    SubmitOrderRequest,
    SubscribeToOrdersRequest,
    SubscribeToTransactionsRequest,
)
from plurex.execution.hosts.v1.orders_pb2 import MarketOrderTif, MarketSizing, NewOrder, OrderState

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)

# The credential names the provider and holds the key. The key decides which account a call is for.
# You give it to a stream once, when you open the stream.
credential = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)
account = gateway.account(credential)
# endregion

# Write each line as soon as it is printed, even when the output goes to a file.
sys.stdout.reconfigure(line_buffering=True)

# region orders
OPEN = (OrderState.ORDER_STATE_PENDING, OrderState.ORDER_STATE_LIVE)
# With one of these statuses, opening the stream again does not help.
FINAL = {
    grpc.StatusCode.UNAUTHENTICATED,
    grpc.StatusCode.PERMISSION_DENIED,
    grpc.StatusCode.UNIMPLEMENTED,
    grpc.StatusCode.NOT_FOUND,
}
open_orders = {}  # order ID -> Order
to_read = set()  # the IDs of orders that closed while no stream was open


def read_closed(order_id):
    request = GetOrderRequest(by_id=GetOrderRequest.ById(order_id=order_id))
    try:
        gone = account.GetOrder(request).order
    except grpc.RpcError as failed:
        # The other orders are still followed. This one is read again at the next reset, unless
        # the host does not have it.
        print("could not read", order_id, failed.code().name)
        if failed.code() == grpc.StatusCode.NOT_FOUND:
            to_read.discard(order_id)
        return
    to_read.discard(order_id)
    print("while away", gone.id, OrderState.Name(gone.state))


def follow_orders():
    while True:
        try:
            stream = account.SubscribeToOrders(SubscribeToOrdersRequest())
            for message in stream:
                kind = message.WhichOneof("message")
                if kind == "reset":
                    held = set(open_orders)
                    open_orders.clear()
                    open_orders.update({order.id: order for order in message.reset.orders})
                    to_read.update(held - set(open_orders))
                    for order_id in list(to_read):
                        read_closed(order_id)
                elif kind == "update":
                    order = message.update.order
                    if order.state in OPEN:
                        open_orders[order.id] = order
                    else:
                        open_orders.pop(order.id, None)
                    change = message.update.change.WhichOneof("change")
                    print(change, order.id, OrderState.Name(order.state))
        except grpc.RpcError as ended:
            if ended.code() in FINAL:
                raise
            time.sleep(1)


# endregion

# region transactions
seen = set()  # the IDs of the postings applied


def apply(posting):
    if posting.id not in seen:
        seen.add(posting.id)
        print(posting.id, posting.amount.value, posting.amount.asset)


def follow_transactions():
    stream = account.SubscribeToTransactions(SubscribeToTransactionsRequest())
    for message in stream:
        kind = message.WhichOneof("message")
        if kind == "opened":
            request = ListTransactionsRequest()
            while True:
                page = account.ListTransactions(request)
                for posting in page.items:
                    apply(posting)
                if not page.HasField("next_cursor"):
                    break
                request.cursor = page.next_cursor
        elif kind == "transaction":
            apply(message.transaction)


# endregion


def trade():
    """Buys a little of one market at once: an order for one stream, and its fee for the other."""
    account.SubmitOrder(
        SubmitOrderRequest(
            order=NewOrder(
                instrument=Instrument(base="BTC", quote="USDT", perp=Instrument.Perp()),
                side=OrderSide.ORDER_SIDE_BUY,
                reduce_only=False,
                market=NewOrder.Market(
                    sizing=MarketSizing(size="2"),
                    time_in_force=MarketOrderTif.MARKET_ORDER_TIF_IOC,
                ),
            )
        )
    )


# Both streams are followed at once, and the order is placed once they have had time to open.
threading.Thread(target=follow_transactions, daemon=True).start()
threading.Timer(2, trade).start()
follow_orders()
