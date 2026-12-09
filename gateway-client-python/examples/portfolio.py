"""Read an account: its balances, positions, margin and history, and set its leverage and
position mode in one market.

Start a gateway that has the paper plugin first, and put a paper account's API key in the
environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
bybit-paper and has funds. The program buys a little of one market and sells it again, so that the
account has something to read.

    pip install plurex
    python portfolio.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os
from collections import defaultdict
from datetime import UTC, datetime, timedelta
from decimal import Decimal

import grpc
from google.protobuf.timestamp_pb2 import Timestamp

from plurex import GatewayClient
from plurex.execution.hosts.v1.account_service_pb2 import (
    GetMarketStateRequest,
    ListClosedOrdersRequest,
    ListFillsRequest,
    ListMarginStatesRequest,
    ListOpenPositionsRequest,
    ListTransactionsRequest,
    ListWalletsRequest,
    SetMarketLeverageRequest,
    SetMarketPositionModeRequest,
    SubmitOrderRequest,
)
from plurex.execution.hosts.v1.common_pb2 import Instrument, OrderSide
from plurex.execution.hosts.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.markets_pb2 import PositionMode
from plurex.execution.hosts.v1.orders_pb2 import MarketOrderTif, MarketSizing, NewOrder
from plurex.execution.hosts.v1.transactions_pb2 import TransactionType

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


def market_order(side, reduce_only):
    """Trades two contracts of the market at once, and answers with the order."""
    return account.SubmitOrder(
        SubmitOrderRequest(
            order=NewOrder(
                instrument=btc_perp,
                side=side,
                reduce_only=reduce_only,
                market=NewOrder.Market(
                    sizing=MarketSizing(size="2"),
                    time_in_force=MarketOrderTif.MARKET_ORDER_TIF_IOC,
                ),
            )
        )
    ).order


# A position to read.
bought = market_order(OrderSide.ORDER_SIDE_BUY, reduce_only=False)


# region paging
def pages(call, request):
    """Every item of a paged listing."""
    while True:
        page = call(request)
        yield from page.items
        if not page.HasField("next_cursor"):
            return
        request.cursor = page.next_cursor


# endregion

# region wallets
for wallet in pages(account.ListWallets, ListWalletsRequest()):
    print(wallet.asset, wallet.total, wallet.available)
# endregion
assert {wallet.asset for wallet in pages(account.ListWallets, ListWalletsRequest())} >= {"USDT"}

# region positions
for position in pages(account.ListOpenPositions, ListOpenPositionsRequest()):
    for side in ("long_side", "short_side"):
        if position.HasField(side):
            held = getattr(position, side)
            print(position.instrument.base, position.instrument.quote, side, held.size)
# endregion
positions = list(pages(account.ListOpenPositions, ListOpenPositionsRequest()))
assert [position.long_side.size for position in positions] == ["2"]

# region margin
for group in pages(account.ListMarginStates, ListMarginStatesRequest()):
    print(group.margin_group_id, group.collateral_value, group.initial_margin, group.value_asset)
    if group.HasField("maintenance_margin_usage"):
        print("  maintenance margin usage", group.maintenance_margin_usage)
# endregion

# region market-state
state = account.GetMarketState(GetMarketStateRequest(instrument=btc_perp)).state
kind = state.WhichOneof("state")
if kind == "derivative":
    collateral = state.derivative.collateral
    print("can open with", collateral.available, collateral.value_asset)
elif kind == "spot":
    print("holds", state.spot.base.available, "base and", state.spot.quote.available, "quote")
# endregion
assert kind == "derivative" and state.derivative.position.long_side.size == "2"

# The position is closed again: a host can refuse to change a market's settings while it has one.
sold = market_order(OrderSide.ORDER_SIDE_SELL, reduce_only=True)
assert not list(pages(account.ListOpenPositions, ListOpenPositionsRequest()))

# region leverage-and-position-mode
setting = account.SetMarketLeverage(
    SetMarketLeverageRequest(instrument=btc_perp, leverage="5")
).leverage_setting
if setting.WhichOneof("setting") == "enabled":
    print("leverage", setting.enabled.leverage)

mode = account.SetMarketPositionMode(
    SetMarketPositionModeRequest(instrument=btc_perp, mode=PositionMode.POSITION_MODE_NETTING)
).mode
# endregion
assert setting.enabled.leverage == "5" and mode == PositionMode.POSITION_MODE_NETTING

# region closed-orders
since = Timestamp()
since.FromDatetime(datetime.now(UTC) - timedelta(hours=1, minutes=5))
request = ListClosedOrdersRequest(
    by_instrument_after=ListClosedOrdersRequest.ByInstrumentAfter(instrument=btc_perp, after=since)
)
closed = {order.id: order for order in pages(account.ListClosedOrders, request)}
# endregion
assert set(closed) == {bought.id, sold.id}

# region fills
request = ListFillsRequest(by_order_id=ListFillsRequest.ByOrderId(order_id="1234"))
for fill in pages(account.ListFills, request):
    print(fill.price, fill.size, [(fee.asset, fee.value) for fee in fill.fees])
# endregion
of_the_buy = ListFillsRequest(by_order_id=ListFillsRequest.ByOrderId(order_id=bought.id))
assert [fill.size for fill in pages(account.ListFills, of_the_buy)] == ["2"]

# region every-fill
# `global` is a Python keyword, so that variant is passed in a dictionary.
every_fill = ListFillsRequest(**{"global": ListFillsRequest.Global()})
# endregion
assert {fill.order_id for fill in pages(account.ListFills, every_fill)} >= set(closed)

# region transactions
fees = defaultdict(Decimal)
for posting in pages(account.ListTransactions, ListTransactionsRequest()):
    if posting.type == TransactionType.TRANSACTION_TYPE_TRADING_FEE:
        fees[posting.amount.asset] += Decimal(posting.amount.value)
# endregion
assert fees["USDT"] < 0
print("fees", dict(fees))
channel.close()
