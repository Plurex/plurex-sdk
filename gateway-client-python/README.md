# plurex

The Python client of the Plurex SDK.

Plurex is one trading API for many exchanges and brokers. You run the gateway on your own machine, and your program
calls it over gRPC. This package holds the Python code generated from the API, and a thin layer over it that does
two things:

- it sends your credential with each call on an account;
- it reads the error that a failed call carries.

It needs Python 3.11 or later.

The documentation is at [docs.plurex.io](https://docs.plurex.io). Start with the
[gateway quickstart](https://docs.plurex.io/quickstart/gateway). The
[API reference](https://docs.plurex.io/api-reference/overview) has every call and type.

## Install

```
pip install plurex
```

## A first call

Start a gateway first. The [Plurex SDK](https://github.com/Plurex/plurex-sdk#starting-a-gateway) explains how. Your
program connects to the gateway at `localhost:7070`.

A host is an exchange or a broker that holds accounts and executes their orders. You do not need an API key to list the
hosts of a gateway:

```python
import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.host_service_pb2 import ListHostsRequest

with grpc.insecure_channel("localhost:7070") as channel:
    gateway = GatewayClient(channel)
    for host in gateway.hosts.ListHosts(ListHostsRequest()).items:
        print(host.id)
```

You make the channel and you close it. `GatewayClient` also takes a `grpc.aio.Channel`. With that channel you `await`
each call.

`GatewayClient` gives you the services of the API:

| You use | For |
|---|---|
| `gateway.hosts` | the hosts, and the markets of each |
| `gateway.venues` | the venues, their markets and their market data |
| `gateway.venue(id, credential)` | one venue: its markets and its market data. The credential is optional |
| `gateway.account(credential)` | reading and trading one account |
| `gateway.paper_account(credential)` | adding and removing the funds of a paper account, and choosing its fees |
| `gateway.assets` | the asset catalogue: which asset a host's name stands for, and what another host calls it |

The requests and responses are in `plurex.execution.hosts.v1`, `plurex.execution.venues.v1`, `plurex.paper.v1` and
`plurex.assets.v1`. What they share, such as `Instrument`, `Credential` and `ErrorDetail`, is in `plurex.common.v1`.

## The credential

A credential is an API key, its secret, and the ID of the provider that the key is for, such as `bybit`. A call on an
account carries the credential of that account. You keep the credential. The gateway does not store it.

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

- The provider of the credential chooses the host, and the key chooses the account. Each host says which provider's
  keys it takes, in `provider_id`.
- For a paper account, use the paper host's provider, such as `bybit-paper`, and the paper account's API key, which
  starts with `plxp_`.
- Printing a `Credential` shows its secret. Do not log a credential.

## Reading an error

A call that fails raises `grpc.RpcError`. `error_detail` reads the error the gateway put in it. The error has a code
for your program to act on, and a message for a person to read.

```python
import grpc

from plurex import ErrorCodes, error_detail
from plurex.common.v1.common_pb2 import Instrument
from plurex.execution.hosts.v1.host_service_pb2 import GetMarketRequest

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
```

- `error_detail` returns `None` when the failure carries no error, for example when the gateway cannot be reached.
- `ErrorCodes` lists the codes. A later version of the API can add a code. If your program gets a code it does not
  know, act on the gRPC status of the failure, `failed.code()`.
- The gateway refuses a request that breaks a rule of the API, with the gRPC status `INVALID_ARGUMENT` and the code
  `VALIDATION_FAILED`. `error.issues` lists each field that is wrong, and why.
- When the code is `RATE_LIMITED`, `error.retry_after` says how long the host asks you to wait before you call it again.
  It is set only when the host says so, which you can check with `error.HasField("retry_after")`.
- When a venue refuses a stream, `error.instruments` lists the instruments it was refused for.

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
