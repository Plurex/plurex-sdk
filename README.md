# plurex-sdk

A strict, unified API over cryptocurrency exchanges, as software you run yourself.

Exchanges differ in the orders they accept, how an order is found again, what their streams report and which
settings can be changed. Plurex does not hide those differences: every exchange declares what it supports, and
a program reads that and branches on it. One integration then works against every exchange, with no code
written for any one of them.

## What is here

Nothing is released yet. This is what the repository is to hold:

| Part | What it is |
|---|---|
| `plurex-api` | the contracts, as `.proto` files: the gRPC API a program is written against, from which a client is generated in any language |
| `plurex-station` | the station: one container, with no store, that serves the API and talks to the exchanges. You run it, with your own exchange keys, from your own address |
| `plurex-sdk-kotlin` | a Kotlin client of the station |
| `plurex-provider-<exchange>` | a provider: one exchange's trading, its market data or both, behind the same contracts. Anyone can write one |
| `plurex-conformance` | the checks a provider runs against its exchange to show that it does what it declares |

## What the station does and does not do

- It reads market data from each exchange directly and places your orders with your own exchange keys. Neither
  passes through anyone else's server.
- Nobody but you can reach it, configure it, update it or switch it off.
- It makes no decision about an order. You choose the exchange, the account and every parameter.
- It keeps no state and sends no telemetry.

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Plurex Technologies Ltd; see [NOTICE](NOTICE).
