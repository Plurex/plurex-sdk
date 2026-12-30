"""Place, find and cancel orders, and recover when a submit has no clear outcome.

Start a gateway that has the paper plugin first, and put a paper account's API key in the
environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
bybit-paper and has funds.

    pip install plurex
    python orders.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os
import time
from decimal import Decimal

import grpc

from plurex import GatewayClient
from plurex.common.v1.common_pb2 import Instrument, OrderSide
from plurex.common.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.account_service_pb2 import (
    CancelAllOrdersRequest,
    CancelOrderRequest,
    CancelOrdersRequest,
    GetOrderRequest,
    ListOpenOrdersRequest,
    SubmitOrderRequest,
)
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest, ListHostsRequest
from plurex.execution.hosts.v1.orders_pb2 import (
    LimitOrderTif,
    MarketOrderTif,
    MarketSizing,
    NewOrder,
    OrderState,
    Trigger,
    TriggerCondition,
    TriggerReferencePrice,
)

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)

# The credential names the provider and holds the key. It is all that says which account a call
# is for.
credential = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)
account = gateway.account(credential)
btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())
# endregion

# region rules
market = gateway.hosts.GetMarket(
    GetMarketRequest(host_id="bybit-paper", instrument=btc_perp)
).market
assert market.status.WhichOneof("status") == "open"

rules = market.order_types.limit
tick = Decimal(rules.price.increment)
price = str(Decimal("58000.123") // tick * tick)  # an example price, put on the market's tick
size = rules.size.min or rules.size.increment  # the least size, where the host publishes one
post_only = rules.options.supports_post_only
assert LimitOrderTif.LIMIT_ORDER_TIF_GTC in rules.options.supported_time_in_force
# endregion

# region submit-limit
order = account.SubmitOrder(
    SubmitOrderRequest(
        order=NewOrder(
            instrument=btc_perp,
            side=OrderSide.ORDER_SIDE_BUY,
            reduce_only=False,
            client_order_id="grid-buy-0041",
            limit=NewOrder.Limit(
                size=size,
                price=price,
                time_in_force=LimitOrderTif.LIMIT_ORDER_TIF_GTC,
                post_only=post_only,
            ),
        )
    )
).order
print(order.id, OrderState.Name(order.state))
# endregion

# region market-by-notional
btc_spot = Instrument(base="BTC", quote="USDT", spot=Instrument.Spot())
buy_250_usdt = NewOrder(
    instrument=btc_spot,
    side=OrderSide.ORDER_SIDE_BUY,
    reduce_only=False,
    market=NewOrder.Market(
        sizing=MarketSizing(notional="250"),
        time_in_force=MarketOrderTif.MARKET_ORDER_TIF_IOC,
    ),
)
# endregion

# region trigger-market
stop = NewOrder(
    instrument=btc_perp,
    side=OrderSide.ORDER_SIDE_SELL,
    reduce_only=True,
    client_order_id="stop-0042",
    trigger_market=NewOrder.TriggerMarket(
        sizing=MarketSizing(size="0.010"),
        time_in_force=MarketOrderTif.MARKET_ORDER_TIF_IOC,
        trigger=Trigger(
            price="64900",
            condition=TriggerCondition.TRIGGER_CONDITION_REF_PRICE_LTE,
            reference=TriggerReferencePrice.TRIGGER_REFERENCE_PRICE_MARK,
        ),
    ),
)
# endregion

# region find
found = account.GetOrder(
    GetOrderRequest(
        by_client_order_id=GetOrderRequest.ByClientOrderId(client_order_id="grid-buy-0041")
    )
).order
# endregion
assert found.id == order.id

# region open-orders
request = ListOpenOrdersRequest(
    by_instrument=ListOpenOrdersRequest.ByInstrument(instrument=btc_perp)
)
for open_order in account.ListOpenOrders(request).items:
    print(open_order.id, OrderState.Name(open_order.state), open_order.size_traded)
# endregion

# region cancel
account.CancelOrder(CancelOrderRequest(by_id=CancelOrderRequest.ById(order_id=order.id)))

results = account.CancelOrders(
    CancelOrdersRequest(
        by_client_order_ids=CancelOrdersRequest.ByClientOrderIds(
            client_order_ids=["grid-buy-0041", "grid-buy-0042"]
        )
    )
).results
for result in results:
    if result.WhichOneof("result") == "failed":
        print(result.identifier, result.failed.error.code)

account.CancelAllOrders(
    CancelAllOrdersRequest(by_instrument=CancelAllOrdersRequest.ByInstrument(instrument=btc_perp))
)
# endregion

# region submit-and-reconcile
UNCLEAR = {
    grpc.StatusCode.UNAVAILABLE,  # UNAVAILABLE
    grpc.StatusCode.DEADLINE_EXCEEDED,  # UPSTREAM_TIMEOUT, or your own deadline
    grpc.StatusCode.UNKNOWN,  # UPSTREAM_FAILURE
    grpc.StatusCode.INTERNAL,  # UNEXPECTED_ERROR
    grpc.StatusCode.CANCELLED,  # the call was cut off before its answer
}
host = next(
    host for host in gateway.hosts.ListHosts(ListHostsRequest()).items if host.id == "bybit-paper"
)


class OutcomeUnknown(Exception):
    """The order may have been placed. Do not submit it again before you know."""


def lookup(order):
    """The request this host takes to find an order by its client order ID."""
    can = host.capabilities.get_order
    if can.supports_by_client_order_id:
        return GetOrderRequest(
            by_client_order_id=GetOrderRequest.ByClientOrderId(
                client_order_id=order.client_order_id
            )
        )
    if can.supports_by_client_order_id_for_instrument:
        return GetOrderRequest(
            by_client_order_id_for_instrument=GetOrderRequest.ByClientOrderIdForInstrument(
                instrument=order.instrument, client_order_id=order.client_order_id
            )
        )
    raise ValueError("This host cannot find an order by its client order ID")


def submit(new_order, looks=5):
    """Submits an order that has a client order ID, and answers with the order. A state of
    REJECTED with a size_traded of zero means that it was not placed. A grpc.RpcError means that
    it was refused."""
    request = lookup(new_order)
    try:
        return account.SubmitOrder(SubmitOrderRequest(order=new_order), timeout=10).order
    except grpc.RpcError as failed:
        if failed.code() not in UNCLEAR:
            raise  # refused: it was not placed
    for look in range(looks):
        time.sleep(2**look)
        try:
            return account.GetOrder(request, timeout=10).order
        except grpc.RpcError as failed:
            # Whatever the lookup failed with, it says nothing about the order. Look again.
            print("lookup failed:", failed.code().name)
    raise OutcomeUnknown(new_order.client_order_id)


# endregion

# The order types that are only built above are built as the contract has them.
assert buy_250_usdt.WhichOneof("type") == "market" and stop.WhichOneof("type") == "trigger_market"

placed = submit(
    NewOrder(
        instrument=btc_perp,
        side=OrderSide.ORDER_SIDE_BUY,
        reduce_only=False,
        client_order_id="grid-buy-0043",
        limit=NewOrder.Limit(
            size=size,
            price=price,
            time_in_force=LimitOrderTif.LIMIT_ORDER_TIF_GTC,
            post_only=post_only,
        ),
    )
)
print("placed", placed.id)
account.CancelOrder(CancelOrderRequest(by_id=CancelOrderRequest.ById(order_id=placed.id)))
channel.close()
