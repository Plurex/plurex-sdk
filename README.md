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
| [`gateway-client-python`](gateway-client-python) | a Python client, the package `plurex`: a thin layer over the generated code |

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
- It contacts Plurex only for paper trading, and only when the provider plugin for paper trading is loaded. It asks
  Plurex Cloud for the list of paper hosts. That request carries no key. When your program calls a paper host, the
  gateway passes the call on to Plurex Cloud, with the paper API key the call carried. Your API keys for exchanges
  are never sent to Plurex Cloud. A paper host accepts only a paper API key, and the gateway refuses a call with
  any other key before anything leaves the gateway.

## Starting a gateway

The gateway is published as two images:

- `gateway:<version>-all` holds the provider plugins for Binance, Bybit, VALR and paper trading, so it needs nothing
  else to start.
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

The provider plugin for paper trading gets its paper hosts from Plurex Cloud, so a gateway started from the `-all`
image calls Plurex Cloud. When the gateway starts, it asks Plurex Cloud for the list of paper hosts. That request is
empty: it carries no key and no credential. After that, when your program calls a paper host, the gateway passes the
call on to Plurex Cloud, with the paper API key the call carried. The gateway starts even when Plurex Cloud cannot be
reached. It lists the paper hosts once Plurex Cloud answers. A gateway without this plugin never calls Plurex Cloud.
For that, use the `gateway:<version>` image and mount the plugins you want.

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

The gateway ignores the `.sha256` files in the directory. To add a plugin to the `-all` image, mount its jar as a
file in `/plugins`.

## When a provider cannot be reached

A gateway does not need every provider to be reachable, either when it starts or later.

- It starts, and serves the hosts and venues of the providers it can reach. Its health check passes.
- For each provider plugin that cannot list its hosts yet, it prints a line on standard error. The line names the
  plugin and gives the reason. The gateway prints it once, and again only if the reason changes:

  ```
  The provider plugin plurex-provider-imp-paper-0.4.0-plugin.jar cannot list its hosts yet and will be asked again: UNAVAILABLE: Plurex Cloud cannot be reached at app.plurex.io:443
  ```

- It asks that plugin again after one second, then after longer waits, never more than one minute apart. When the
  plugin answers, the gateway lists its hosts and prints them. You do not need to restart anything.
- Until then, that plugin's hosts are not in the gateway's list of hosts. A call for a host or a venue that is not
  listed, or with a credential whose provider has no host listed, fails with `UNAVAILABLE`. The error message names
  the plugin that is not ready. Once every plugin has answered, such a call fails with `NOT_FOUND` instead.
- If a provider whose hosts are listed cannot be reached later, a call to it fails with `UNAVAILABLE`. If the
  provider does not answer in time, the call fails with `UPSTREAM_TIMEOUT`. A stream ends with `UNAVAILABLE`. Calls
  to other providers are not affected. When the provider can be reached again, make the call again. For a stream,
  read the current state and then open the stream again.
- The gateway reads an exchange's list of markets once an hour. If the exchange cannot be reached then, the gateway
  keeps using the list it has, until that list is two hours old. After that, a call that needs the list fails with
  `UNAVAILABLE` until the exchange answers.

## Building

Build with Gradle, on JDK 17.

```
./gradlew build          # generate from the API, lint, test, coverage
./gradlew ktfmtFormat    # format the Kotlin
buf lint                 # lint the API
```

Test coverage reports are written to `<module>/build/reports/jacoco/test/`.

The Python client is not part of the Gradle build. Build it in [`gateway-client-python`](gateway-client-python), on
Python 3.11 or later:

```
pip install --group dev  # the build, test and lint tools
pip install -e .         # generate from the API, and install the client from this directory
pytest                   # test
ruff format . && ruff check .
python -m build          # the sdist and the wheel, in dist/
```

Its code is generated from the API when the package is built, and is not committed.
[`examples/first_calls.py`](gateway-client-python/examples/first_calls.py) runs against a gateway at `localhost:7070`.

## Releasing

A release is a run of the Release workflow, started by hand on `main`, where you choose patch, minor or major. It
publishes the following at the next version, then pushes the tag:

- every module except the gateway, as a jar in group `io.plurex.sdk`, with its sources, its test fixtures if it has any,
  and, for a provider plugin, its plugin jar `-plugin.jar`;
- the gateway, as the container image `gateway`, under two tags: `<version>`, which holds no provider plugin, and
  `<version>-all`, which holds the plugins for Binance, Bybit, VALR and paper trading;
- each provider plugin's jar and its SHA-256 checksum, attached to the GitHub release.

It also builds the Python client at the same version, as the package `plurex`. The package is not published yet: its
two files are kept with the workflow run, as the artifact `python-package`.

Each version is published only once. `./gradlew publishToMavenLocal` puts the jars in your local Maven repository, at a
version that no release can have.

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Plurex Technologies Ltd; see [NOTICE](NOTICE).
