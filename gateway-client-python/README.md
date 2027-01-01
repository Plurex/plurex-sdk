# plurex

The Python client of the [Plurex SDK](https://github.com/Plurex/plurex-sdk): one trading API for many exchanges.

It needs Python 3.11 or later.

## Install

```
pip install plurex
```

## A first call

First [start a gateway](https://github.com/Plurex/plurex-sdk#quick-start) on your own machine. Then list the
exchanges you can trade on. This needs no API key:

```python
import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.host_service_pb2 import ListHostsRequest

gateway = GatewayClient(grpc.insecure_channel("localhost:7070"))
for host in gateway.hosts.ListHosts(ListHostsRequest()).items:
    print(host.id)
```

## Use an account

Give the gateway client your API key, its secret and the ID of the exchange:

```python
import os

from plurex.execution.hosts.v1.account_service_pb2 import ListWalletsRequest
from plurex.common.v1.credentials_pb2 import Credential

credential = Credential(
    provider_id="bybit",
    api_key=Credential.ApiKey(
        key=os.environ["BYBIT_API_KEY"], secret=os.environ["BYBIT_API_SECRET"]
    ),
)

account = gateway.account(credential)
for wallet in account.ListWallets(ListWalletsRequest()).items:
    print(wallet.asset, wallet.available)
```

The client sends the key with each call, and the gateway does not store it.
Printing a `Credential` shows its secret, so never log one.

For a [paper account](https://docs.plurex.io/quickstart/paper), use the ID of a paper exchange, such as `bybit-paper`,
and the paper account's key.

## Learn more

- [Examples](https://github.com/Plurex/plurex-sdk/tree/main/gateway-client-python/examples)
- [Using a client](https://docs.plurex.io/gateway/clients): the services, credentials and errors
- [Guides](https://docs.plurex.io/guides/orders) to orders, accounts and market data
- [API reference](https://docs.plurex.io/api-reference/overview)

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
