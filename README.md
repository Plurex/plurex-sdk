# plurex-sdk

A strict, unified API over cryptocurrency exchanges, as software you run yourself.

Exchanges differ in the orders they accept, how an order is found again, what their streams report and which
settings can be changed. Plurex does not hide those differences: every exchange declares what it supports, and
a program reads that and branches on it. One integration then works against every exchange, with no code
written for any one of them.

## What is here

Nothing is released yet.

| Part | What it is | State |
|---|---|---|
| [`plurex-api`](plurex-api) | the contract, as `.proto` files: the gRPC API a program is written against, from which a client is generated in any language | in draft |
| `plurex-gateway` | the gateway: one container, with no store, that serves the API and talks to the exchanges. You run it, with your own exchange keys, from your own address | to come |
| [`plurex-sdk-kotlin`](plurex-sdk-kotlin) | a Kotlin client of the gateway | a first version over the generated code: the calls, the account's credential on each, and each request checked against the contract's rules |
| `plurex-provider-<exchange>` | a provider: one exchange's trading behind the API, as a Kotlin jar a gateway loads. Anyone can write one | to come |
| `plurex-conformance` | the checks a provider runs against its exchange to show that it does what it declares | to come |

## Building

Gradle, on JDK 17.

```
./gradlew build          # generate from the contract, lint, test, coverage
./gradlew ktfmtFormat    # format the Kotlin
buf lint                 # lint the contract
```

Coverage is written to `<module>/build/reports/jacoco/test/`.

## What the gateway does and does not do

- It places your orders with your own exchange keys, which pass through nobody else's server. It carries no
  market data: a program that trades has its prices from somewhere already.
- Nobody but you can reach it, configure it, update it or switch it off.
- It makes no decision about an order. You choose the exchange, the account and every parameter.
- It keeps no state and sends no telemetry.

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Plurex Technologies Ltd; see [NOTICE](NOTICE).
