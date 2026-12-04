# plurex-sdk

A strict, unified trading API over exchanges and brokers, as a gateway you run yourself.

Exchanges and brokers differ in the orders they accept, how an order is found again, what their streams report
and which settings can be changed. Plurex does not hide those differences: each one declares what it supports,
and a program reads that and branches on it. One integration then works against all of them, with no code
written for any one.

## How it fits together

- **The gateway** is one process you run. A program connects to it over gRPC and trades through it, with your
  own exchange keys, from your own address.
- **An execution host** is a place orders are executed: an exchange or a broker. The gateway offers every
  execution host through the same API, and each says what it supports.
- **A provider plugin** adds an execution host to a gateway. It is a Kotlin jar that puts one exchange or broker
  behind the interface every execution host has. Anyone can write one.
- **The conformance suite** is what a provider plugin is held to: one definition of correct behaviour, written
  as a suite that runs against the plugin's exchange. See [CONFORMANCE.md](CONFORMANCE.md).
- **A client** is generated from the gRPC API, in any language gRPC supports. A program is written against the
  API and nothing else.

## What is here

Released at 0.3.1, to registries that are private until the kit is opened. [Releasing](#releasing) says what a
release publishes.

The gateway:

| Part | What it is |
|---|---|
| [`plurex-gateway-api`](plurex-gateway-api) | the gRPC API, as `.proto` files: what a program is written against |
| [`plurex-gateway`](plurex-gateway) | the gateway: one container, with no store, serving the API over its plugins |
| [`plurex-gateway-client-kotlin`](plurex-gateway-client-kotlin) | a Kotlin client, thin over the generated code |

Provider plugins:

| Part | What it is |
|---|---|
| [`plurex-provider`](plurex-provider) | what a plugin is written against: `ExecutionHost`, `ExecutionVenue`, their model |
| [`plurex-provider-conformance`](plurex-provider-conformance) | the conformance suite, for a host and for a venue |
| `plurex-provider-lib-<what>` | what plugins share: [`-json`](plurex-provider-lib-json), [`-ws`](plurex-provider-lib-ws), [`-http`](plurex-provider-lib-http), [`-grpc`](plurex-provider-lib-grpc) |
| [`plurex-provider-imp-binance`](plurex-provider-imp-binance) | Binance: spot, USDⓈ-M and COIN-M. [Conformance](plurex-provider-imp-binance/CONFORMANCE.md) |
| [`plurex-provider-imp-bybit`](plurex-provider-imp-bybit) | Bybit: spot, linear and inverse perpetuals. [Conformance](plurex-provider-imp-bybit/CONFORMANCE.md) |
| [`plurex-provider-imp-valr`](plurex-provider-imp-valr) | VALR: spot and perpetuals. [Conformance](plurex-provider-imp-valr/CONFORMANCE.md) |
| [`plurex-provider-imp-paper`](plurex-provider-imp-paper) | paper: the Plurex cloud's paper hosts, reached at `app.plurex.io` |

- A provider plugin is built as a jar, `-plugin.jar`, that a gateway loads from its plugins directory.
- A plugin reads its settings from the gateway's environment, as `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`.
- `PLUREX_PROVIDER_<PROVIDER>_ENV` picks its exchange's environment: `prod` (the default), `test` or `demo`.

## What the gateway does and does not do

- It places your orders with your own exchange keys, which pass through nobody else's server.
- It passes an exchange's market data through to you over your own connection, and keeps and shares none of it.
- It makes no decision about an order. You choose the execution host, the account and every parameter.
- Nobody but you can reach it, configure it, update it or switch it off.
- It keeps no state and sends no telemetry.
- It reaches Plurex for paper alone, and only with the paper plugin mounted: a call on a paper host is passed on
  to the Plurex cloud with the paper key it carried. An exchange's key is never sent there: a paper host takes
  a paper key and no other, and the gateway refuses the mix before anything leaves it.

## Building

Gradle, on JDK 17.

```
./gradlew build          # generate from the API, lint, test, coverage
./gradlew ktfmtFormat    # format the Kotlin
buf lint                 # lint the API
```

Coverage is written to `<module>/build/reports/jacoco/test/`.

## Releasing

A release is a run of the Release workflow, started by hand on `main` with a choice of patch, minor or major.
It publishes, at the next version, and then pushes the tag:

- every module but the gateway as a jar of group `io.plurex.sdk`, with its sources, its test fixtures where it
  has them, and for a provider its plugin jar, `-plugin.jar`;
- the gateway as the image `plurex-gateway`;
- each provider's plugin jar, attached to the GitHub release.

A version is published once. `./gradlew publishToMavenLocal` puts the jars in the local Maven repository, at a
version no release can have.

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Plurex Technologies Ltd; see [NOTICE](NOTICE).
