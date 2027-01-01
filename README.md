# The Plurex SDK

[![Check](https://github.com/Plurex/plurex-sdk/actions/workflows/check.yml/badge.svg?branch=main)](https://github.com/Plurex/plurex-sdk/actions/workflows/check.yml?query=branch%3Amain)
[![Docs](https://img.shields.io/badge/docs-docs.plurex.io-blue)](https://docs.plurex.io)
[![PyPI](https://img.shields.io/pypi/v/plurex)](https://pypi.org/project/plurex/)
[![npm](https://img.shields.io/npm/v/@plurex/sdk)](https://www.npmjs.com/package/@plurex/sdk)
[![NuGet](https://img.shields.io/nuget/v/Plurex)](https://www.nuget.org/packages/Plurex)
[![crates.io](https://img.shields.io/crates/v/plurex)](https://crates.io/crates/plurex)
[![Licence](https://img.shields.io/badge/licence-Apache%202.0-blue)](LICENSE)

One trading API for many exchanges. Write your program once, in the language you like, and trade on Binance, Bybit,
VALR or a paper account.

- **You run it.** The gateway runs on your own machine and talks to the exchanges directly. Your exchange keys are never
  sent to Plurex.
- **Paper and real accounts work the same way.** To move from one to the other, change the API key.
- **Anyone can add an exchange**, by writing a plugin.

```
your program  ──►  the gateway, on your machine  ──►  Binance, Bybit, VALR
                                                 ──►  Plurex Cloud, for paper trading
```

## Contents

- [Quick start](#quick-start)
- [Clients](#clients)
- [Exchanges](#exchanges)
- [What the gateway does not do](#what-the-gateway-does-not-do)
- [Trust and verify](#trust-and-verify)
- [Documentation](#documentation)
- [Contributing](#contributing)

## Quick start

Start a gateway:

```
docker run --rm -p 127.0.0.1:7070:7070 ghcr.io/plurex/gateway:0.12.0-all
```

Install a client, here for Python:

```
pip install plurex
```

List the exchanges you can trade on. This needs no API key:

```python
import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.host_service_pb2 import ListHostsRequest

gateway = GatewayClient(grpc.insecure_channel("localhost:7070"))
for host in gateway.hosts.ListHosts(ListHostsRequest()).items:
    print(host.id)
```

```
binance
bybit
valr
```

It also lists the paper exchanges of Plurex Cloud, such as `bybit-paper`, when the gateway can reach it.

### Place an order

This buys 25 USDT of bitcoin with pretend money, in
[Bybit's demo environment](https://docs.plurex.io/gateway/providers#settings).

1. Make an API key in Bybit's demo environment, and set it as `BYBIT_API_KEY` and `BYBIT_API_SECRET`.
2. Stop the gateway, and start it again for that environment:

   ```
   docker run --rm -p 127.0.0.1:7070:7070 -e PLUREX_PROVIDER_BYBIT_ENV=demo ghcr.io/plurex/gateway:0.12.0-all
   ```

3. Add this to the program above, and run it:

```python
import os
import uuid

from plurex.common.v1.common_pb2 import Instrument, OrderSide
from plurex.common.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.account_service_pb2 import SubmitOrderRequest
from plurex.execution.hosts.v1.orders_pb2 import MarketOrderTif, MarketSizing, NewOrder

credential = Credential(
    provider_id="bybit",
    api_key=Credential.ApiKey(
        key=os.environ["BYBIT_API_KEY"], secret=os.environ["BYBIT_API_SECRET"]
    ),
)
account = gateway.account(credential)

order = NewOrder(
    instrument=Instrument(base="BTC", quote="USDT", spot=Instrument.Spot()),
    side=OrderSide.ORDER_SIDE_BUY,
    reduce_only=False,
    client_order_id=str(uuid.uuid4()),
    market=NewOrder.Market(
        sizing=MarketSizing(notional="25"),
        time_in_force=MarketOrderTif.MARKET_ORDER_TIF_IOC,
    ),
)
print(account.SubmitOrder(SubmitOrderRequest(order=order)).order.id)
```

Next, read the guides to [orders](https://docs.plurex.io/guides/orders) and
[market data](https://docs.plurex.io/guides/market-data).

> Without `PLUREX_PROVIDER_BYBIT_ENV`, the gateway uses the real exchange, and an order trades with real money. You can
> also practise with a [paper account](https://docs.plurex.io/quickstart/paper).

## Clients

| Language | Install | Examples |
|---|---|---|
| [Python](gateway-client-python/README.md) | `pip install plurex` | [examples](gateway-client-python/examples) |
| [TypeScript](gateway-client-typescript/README.md) | `npm install @plurex/sdk` | [examples](gateway-client-typescript/examples) |
| [C#](gateway-client-csharp/README.md) | `dotnet add package Plurex` | [examples](gateway-client-csharp/examples) |
| [Go](gateway-client-go/README.md) | `go get github.com/plurex/plurex-sdk/gateway-client-go` | [examples](gateway-client-go/examples) |
| [Rust](gateway-client-rust/README.md) | `cargo add plurex` | [examples](gateway-client-rust/examples) |
| [Kotlin](https://docs.plurex.io/gateway/clients#the-kotlin-client) | `io.plurex.sdk:gateway-client-kotlin` | [examples](gateway-client-kotlin/examples) |

The API is gRPC, so you can also
[generate a client for another language](https://docs.plurex.io/gateway/clients#other-languages).

## Exchanges

| Exchange | Trade | Environments | Conformance |
|---|---|---|---|
| [Binance](provider-imp-binance/README.md) | spot and perpetuals | real, demo, test | [Fully covered](provider-imp-binance/CONFORMANCE.md) |
| [Bybit](provider-imp-bybit/README.md) | spot and perpetuals | real, demo, test | [Fully covered](provider-imp-bybit/CONFORMANCE.md) |
| [VALR](provider-imp-valr/README.md) | spot and perpetuals | real | [Fully covered](provider-imp-valr/CONFORMANCE.md) |
| [Paper trading](provider-imp-paper/README.md) | models of real exchanges | paper | |

Every exchange must pass the same [conformance suite](CONFORMANCE.md), which runs against the exchange itself. To add
one, see [Write a provider plugin](https://docs.plurex.io/gateway/write-a-provider).

## What the gateway does not do

- It does not store your keys, your orders or anything else.
- It sends no telemetry.
- It makes no decision about an order. Your program chooses the exchange, the account and the order.
- It never sends your exchange keys to Plurex Cloud. With the paper trading plugin, which the `-all` image has, it asks
  Plurex Cloud for the list of paper exchanges when it starts, and passes on your calls to them.

## Trust and verify

Your program gives the gateway your exchange API keys, and the gateway uses them to trade on your account. You do not
have to trust us that it is safe. You can check it yourself:

- **Read it.** All of the source is here.
- **Check it.** Every file and image we publish is signed, and the signature shows the commit it was built from.
- **Build it.** One command builds a release from source and compares it with what we published.
- **Have it audited.** Give your coding agent [our audit prompt](VERIFYING.md#ask-an-agent-for-a-security-audit).

[VERIFYING.md](VERIFYING.md) shows how. To report a security problem, see [SECURITY.md](SECURITY.md).

## Documentation

Everything else is at [docs.plurex.io](https://docs.plurex.io):

- [How Plurex works](https://docs.plurex.io/how-plurex-works)
- [Run the gateway](https://docs.plurex.io/gateway/run)
- [Guides](https://docs.plurex.io/guides/orders) to orders, accounts and market data
- [API reference](https://docs.plurex.io/api-reference/overview)

Until version 1.0.0, a new minor version, such as 0.5.0 to 0.6.0, can contain breaking changes. A new patch version, such
as 0.5.0 to 0.5.1, cannot.
Each [release](https://github.com/Plurex/plurex-sdk/releases) lists what changed.

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) says how to propose a change and how to build the SDK.

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Plurex Technologies Ltd; see [NOTICE](NOTICE).

The names and logos of the exchanges are their own. None of them runs or endorses Plurex.
