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

The current version is 0.4.0. It is published to registries that are private until the SDK is opened.
[Releasing](#releasing) says what a release publishes.

The gateway:

| Part | What it is |
|---|---|
| [`gateway-api`](gateway-api) | the gRPC API, as `.proto` files: what your program is written against |
| [`gateway`](gateway) | the gateway: one container that stores nothing and serves the API through its plugins |
| [`gateway-client-kotlin`](gateway-client-kotlin) | a Kotlin client: a thin layer over the generated code |

Provider plugins:

| Part | What it is |
|---|---|
| [`provider`](provider) | what a plugin is written against: `ExecutionHost`, `ExecutionVenue`, their model |
| [`provider-conformance`](provider-conformance) | the conformance suite, for a host and for a venue |
| `provider-lib-<what>` | code that plugins share: [`-json`](provider-lib-json), [`-ws`](provider-lib-ws), [`-http`](provider-lib-http), [`-grpc`](provider-lib-grpc) |
| [`provider-imp-binance`](provider-imp-binance) | Binance: spot, USDⓈ-M and COIN-M. [Conformance](provider-imp-binance/CONFORMANCE.md) |
| [`provider-imp-bybit`](provider-imp-bybit) | Bybit: spot, linear and inverse perpetuals. [Conformance](provider-imp-bybit/CONFORMANCE.md) |
| [`provider-imp-valr`](provider-imp-valr) | VALR: spot and perpetuals. [Conformance](provider-imp-valr/CONFORMANCE.md) |
| [`provider-imp-paper`](provider-imp-paper) | paper trading: gives the gateway the paper hosts of Plurex Cloud |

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

## Starting a gateway

The gateway is published as two images:

- `gateway:<version>-all` holds the provider plugins for Binance, Bybit and VALR, so it needs nothing else to start.
- `gateway:<version>` holds no provider plugin. You mount the plugin jars you want at `/plugins`.

[`compose.yaml`](compose.yaml) starts a gateway from the `-all` image:

```
docker compose up
```

- Your program connects to `localhost:7070`. The port is published only to your own machine.
- No key is set anywhere. Each call carries its own.
- To change a plugin's setting, set its variable before you run the command, such as
  `PLUREX_PROVIDER_BYBIT_ENV=demo`.
- Until the image's registry is open, set `PLUREX_GATEWAY_IMAGE` to where you pull the image from.

The `-all` image does not hold the paper plugin. A gateway with the paper plugin asks Plurex Cloud for the paper
hosts when it starts, and does not start without an answer. A gateway started from the `-all` image never calls
Plurex Cloud.

To choose the plugins yourself, download each jar and its checksum from the GitHub release, check the jar, and mount
the directory into the plain image:

```
mkdir plugins && cd plugins
curl -LO https://github.com/Plurex/plurex-sdk/releases/download/0.4.0/plurex-provider-imp-bybit-0.4.0-plugin.jar
curl -LO https://github.com/Plurex/plurex-sdk/releases/download/0.4.0/plurex-provider-imp-bybit-0.4.0-plugin.jar.sha256
sha256sum -c plurex-provider-imp-bybit-0.4.0-plugin.jar.sha256
cd ..
docker run --rm -p 127.0.0.1:7070:7070 -v "$PWD/plugins:/plugins:ro" gateway:0.4.0
```

The gateway ignores the `.sha256` files in the directory. To add a plugin to the `-all` image, such as the paper
plugin, mount its jar as a file in `/plugins`.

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
- the gateway, as the container image `gateway`, under two tags: `<version>`, which holds no provider plugin, and
  `<version>-all`, which holds the plugins for Binance, Bybit and VALR;
- each provider plugin's jar and its SHA-256 checksum, attached to the GitHub release.

Each version is published only once. `./gradlew publishToMavenLocal` puts the jars in your local Maven repository, at a
version that no release can have.

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Plurex Technologies Ltd; see [NOTICE](NOTICE).
