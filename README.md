# plurex-sdk

One strict trading API for many exchanges and brokers, served by a gateway you run yourself.

Plurex is one API in two places: Plurex Cloud, which we run at `app.plurex.io`, and the gateway, which you run. This
repository holds the gateway and everything it is built from.

Exchanges and brokers differ in the orders they accept, how you look up an order later, what their streams report and
which settings you can change. Plurex does not hide those differences: each one declares what it supports, and your
program reads that and branches on it. One program then works with all of them, with no code written for any single one.

## How it fits together

- **The gateway** is one process you run. Your program connects to it over gRPC and trades through it, with your own
  exchange keys, from your own address.
- **An execution host**, or host, is the exchange or broker that holds an account and executes its orders. The
  gateway offers every host through the same API, and each one says what it supports.
- **An execution venue** is a place where markets trade and prices form. The gateway reads market data from it. An
  exchange is often both a host and a venue.
- **A provider plugin** adds an exchange or a broker to a gateway. It is a Kotlin jar that makes one exchange or broker
  work through the same interface as every other. Anyone can write one.
- **The conformance suite** is the test suite every provider plugin is checked against: one definition of correct
  behaviour, run against the plugin's exchange. See [CONFORMANCE.md](CONFORMANCE.md).
- **A client** is generated from the gRPC API, in any language gRPC supports. Your program is written against the API
  and nothing else.

## What is here

The current version is 0.3.1. It is published to registries that are private until the kit is opened.
[Releasing](#releasing) says what a release publishes.

The gateway:

| Part | What it is |
|---|---|
| [`plurex-gateway-api`](plurex-gateway-api) | the gRPC API, as `.proto` files: what your program is written against |
| [`plurex-gateway`](plurex-gateway) | the gateway: one container that stores nothing and serves the API through its plugins |
| [`plurex-gateway-client-kotlin`](plurex-gateway-client-kotlin) | a Kotlin client: a thin layer over the generated code |

Provider plugins:

| Part | What it is |
|---|---|
| [`plurex-provider`](plurex-provider) | what a plugin is written against: `ExecutionHost`, `ExecutionVenue`, their model |
| [`plurex-provider-conformance`](plurex-provider-conformance) | the conformance suite, for a host and for a venue |
| `plurex-provider-lib-<what>` | code that plugins share: [`-json`](plurex-provider-lib-json), [`-ws`](plurex-provider-lib-ws), [`-http`](plurex-provider-lib-http), [`-grpc`](plurex-provider-lib-grpc) |
| [`plurex-provider-imp-binance`](plurex-provider-imp-binance) | Binance: spot, USDⓈ-M and COIN-M. [Conformance](plurex-provider-imp-binance/CONFORMANCE.md) |
| [`plurex-provider-imp-bybit`](plurex-provider-imp-bybit) | Bybit: spot, linear and inverse perpetuals. [Conformance](plurex-provider-imp-bybit/CONFORMANCE.md) |
| [`plurex-provider-imp-valr`](plurex-provider-imp-valr) | VALR: spot and perpetuals. [Conformance](plurex-provider-imp-valr/CONFORMANCE.md) |
| [`plurex-provider-imp-paper`](plurex-provider-imp-paper) | paper trading: gives the gateway the paper hosts of Plurex Cloud |

- Each provider plugin is built as a jar whose name ends `-plugin.jar`, which the gateway loads from its plugins
  directory.
- A plugin reads its settings from the gateway's environment variables, named `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`.
- `PLUREX_PROVIDER_<PROVIDER>_ENV` chooses which environment of the exchange the plugin uses: `prod` (the default),
  `test` or `demo`.

## What the gateway does and does not do

- It places your orders with your own exchange keys, which pass through nobody else's server.
- It passes an exchange's market data through to you over your own connection, and does not keep or share any of it.
- It makes no decision about an order. You choose the execution host, the account and every parameter.
- Nobody but you can reach it, configure it, update it or switch it off.
- It keeps no state and sends no telemetry.
- It contacts Plurex only for paper trading, and only when the paper plugin is loaded: a call to a paper host is passed
  on to Plurex Cloud with the paper key it carried. Your exchange keys are never sent there: a paper host accepts
  only a paper key, and the gateway refuses any other key before anything leaves it.

## Building

Build with Gradle, on JDK 17.

```
./gradlew build          # generate from the API, lint, test, coverage
./gradlew ktfmtFormat    # format the Kotlin
buf lint                 # lint the API
```

Test coverage reports are written to `<module>/build/reports/jacoco/test/`.

## Releasing

A release is a run of the Release workflow, started by hand on `main`, where you choose patch, minor or major. It
publishes the following at the next version, then pushes the tag:

- every module except the gateway, as a jar in group `io.plurex.sdk`, with its sources, its test fixtures if it has any,
  and, for a provider plugin, its plugin jar `-plugin.jar`;
- the gateway, as the container image `plurex-gateway`;
- each provider plugin's jar, attached to the GitHub release.

Each version is published only once. `./gradlew publishToMavenLocal` puts the jars in your local Maven repository, at a
version that no release can have.

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Plurex Technologies Ltd; see [NOTICE](NOTICE).
