"""Connect to a gateway that serves TLS, trusting the certificate chain it was given.

Start a gateway that serves TLS at gateway.internal.example:7070, and put its certificate chain in
tls/chain.pem. This example needs no API key, because listing hosts needs none.

    pip install plurex
    python tls.py

To call a gateway that serves in plaintext instead, set PLUREX_GATEWAY to its address.
"""

import os

# region setup
import grpc

# endregion
from plurex import GatewayClient
from plurex.execution.hosts.v1.host_service_pb2 import ListHostsRequest

if "PLUREX_GATEWAY" in os.environ:  # the tests of these examples set it, to call a gateway instead
    channel = grpc.insecure_channel(os.environ["PLUREX_GATEWAY"])
else:
    # region setup
    with open("tls/chain.pem", "rb") as f:
        channel = grpc.secure_channel(
            "gateway.internal.example:7070",
            grpc.ssl_channel_credentials(root_certificates=f.read()),
        )
    # endregion

assert GatewayClient(channel).hosts.ListHosts(ListHostsRequest()).items
channel.close()
