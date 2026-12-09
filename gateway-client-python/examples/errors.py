"""Read the error of a call that fails: its gRPC status, its code and its issues.

Start a gateway first. This example needs no API key. The request it makes breaks a rule of the
contract, so the client refuses it and it is never sent.

    pip install plurex
    python errors.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os

import grpc

from plurex import GatewayClient, error_detail
from plurex.execution.hosts.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)
# endregion

# region read-error
lowercase = Instrument(base="btc", quote="USDT", spot=Instrument.Spot())
try:
    gateway.hosts.GetMarket(GetMarketRequest(host_id="bybit", instrument=lowercase))
except grpc.RpcError as error:
    detail = error_detail(error)
    if detail is None:
        raise  # no ErrorDetail: the connection failed, or your own deadline passed
    print(error.code(), detail.code)
    for issue in detail.issues:
        print(issue.path, "-", issue.message)
# endregion

assert detail.code == "VALIDATION_FAILED"
assert [issue.path for issue in detail.issues] == ["instrument.base"]
channel.close()
