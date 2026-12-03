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
  as a suite that runs. It runs against the plugin's exchange or broker and shows that the host does what the
  unified API says and what the host itself declares. [CONFORMANCE.md](CONFORMANCE.md) says why it is strict,
  how it is run and where each provider stands.
- **A client** is generated from the gRPC API, in any language gRPC supports. A program is written against the
  API and nothing else.

## What is here

Released at 0.3.1, to registries that are private until the kit is opened. [Releasing](#releasing) says what a
release publishes.

The gateway:

| Part | What it is | State |
|---|---|---|
| [`plurex-gateway-api`](plurex-gateway-api) | the gRPC API, as `.proto` files: what a program is written against, and what a client is generated from | in draft |
| [`plurex-gateway`](plurex-gateway) | the gateway: one container, with no store, that serves the API over the execution hosts and venues its provider plugins add | the server: the host and account services over the hosts of the plugin jars in its plugins directory, the paper service for those of them that are paper hosts, the venue service over the venues of those jars, with a stream's follower that falls behind cut off as a slow consumer, each call's credential, each request held to the API's rules, errors as gRPC statuses, health, TLS when given a certificate, and a `Dockerfile`; a plugin reads its own settings from the gateway's environment, each the variable `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`, and with none set it reaches its exchange's production; `PLUREX_PROVIDER_<PROVIDER>_ENV` is `prod`, `test` or `demo`, and the gateway prints where each provider is pointed when it starts |
| [`plurex-gateway-client-kotlin`](plurex-gateway-client-kotlin) | a Kotlin client, thin over the code generated from the API | the calls, the account's credential on each, and each request checked against the API's rules |

Provider plugins:

| Part | What it is | State |
|---|---|---|
| [`plurex-provider`](plurex-provider) | what a provider plugin is written against: the API's calls as a Kotlin interface, `ExecutionHost`, and `PaperAccountHost` for what a paper host has of its own, with a model of its own, and what a host is built with | the interface, the model, the market catalogue, which can be started from markets its caller kept and tells it each load, the checks a host makes of an order and of a call before its exchange is called, and what a host names its orders and pages its listings with; for a venue, `ExecutionVenue` with its model and the checks of a call before the exchange is reached, the same catalogue for a venue's markets, the order book translator, which turns a snapshot, absolute or relative deltas, or the whole book every time into a reset and then updates, and the derivations that hold their state in one stream: the best bid and ask from a book, and candles from trades; and `ProviderSettings`, a plugin's own settings read from its gateway's environment, with `ProviderEnvironment`, the kinds of environment an exchange has, which is how one is pointed at its exchange's test or demo environment |
| [`plurex-provider-conformance`](plurex-provider-conformance) | the conformance suite, for a host and for a venue. Whoever runs a host's gives it a top of book, so that it can price an order to rest or to trade; a venue's only reads | a host's run, with its fixtures, the markets it picks and its report, and the checks of every call, stream, capability and error code: a host's description, its markets, each held to a venue the host names and to a status that says something, the portfolio, the settings, orders that rest, are refused and trade, the streams, the transactions and the credentials. A venue's run, with the markets it picks and its report, and its checks: the description and the markets, every read a market declares and the refusal of every one it does not, every stream held to a reset of each market and then updates, a book kept from a stream against the book read beside it, an emulated read and stream against what it is made from, the requests a stream refuses, and the credential. A slice, which is one run stated in full with the skips it accepts, and a provider's plan of slices with its coverage and its overall status. Its test fixtures hold an exchange in memory for each, which the suite and the gateway's tests are run against, and what runs a provider's slices against its real exchange; its [template](plurex-provider-conformance/CONFORMANCE_TEMPLATE.md) is the shape of a provider's `CONFORMANCE.md` |
| `plurex-provider-lib-<what>` | what provider plugins share that brings a library with it, so that a plugin takes only what it uses | [`-json`](plurex-provider-lib-json): the serializers an exchange's decimals need; [`-ws`](plurex-provider-lib-ws): an exchange's stream over a websocket, private or public, where a public one holds a bounded buffer for its reader and ends as `SLOW_CONSUMER` when it is overrun; [`-http`](plurex-provider-lib-http): a request's signature, and what sending one fails with; [`-grpc`](plurex-provider-lib-grpc): the API's messages to and from a plugin's model, for hosts and for venues, an error as a gRPC status, and a host and a venue reached over the API, which the gateway serves with and a plugin for hosts served elsewhere is made of; its test fixtures hold a host's and a venue's answers to the API's rules |
| [`plurex-provider-imp-binance`](plurex-provider-imp-binance) | the provider plugin for Binance | its client for the three APIs, spot, USDⓈ-M and COIN-M; the host: the spot markets and the perpetuals of both futures APIs, each on the venue `binance` and with its status, the portfolio's reads, orders and fills, leverage and position mode, the futures wallets' transactions, and the order stream; Binance finds an order by a client's ID, and lists closed orders and fills, only within a market, takes a futures trigger order only through a service the host does not use, and has no transaction stream. Its venue, `binance`, which takes no credential: the spot markets, the perpetuals and the dated futures Binance lists, each with its status, and of each its book, best bid and ask, trades, prices, statistics, indicative funding, open interest, candles and funding periods as Binance has them, read and streamed but for open interest, which is read alone, and with the streamed best bid and ask made from the top of Binance's partial book, a stream being one connection to its API's public endpoint. Its settings say which of Binance's environments it reaches (`PLUREX_PROVIDER_BINANCE_ENV`), which of its components it is of (`PLUREX_PROVIDER_BINANCE_COMPONENTS`) and, to override one, where each is reached (`PLUREX_PROVIDER_BINANCE_SPOT_REST_URL` and its like). Built as a plugin jar, `-plugin.jar`, that a gateway loads; [CONFORMANCE.md](plurex-provider-imp-binance/CONFORMANCE.md) |
| [`plurex-provider-imp-bybit`](plurex-provider-imp-bybit) | the provider plugin for Bybit | its V5 client; the host: the spot markets and the linear and inverse perpetuals of Bybit's listing, each on the venue `bybit` and with its status, the portfolio's reads, orders and fills, leverage and position mode, transactions, and the order stream, Bybit having no transaction stream; the venue `bybit`, which takes no credential: the spot markets, the linear and inverse perpetuals and the dated futures Bybit lists, each with its status, and of each its book, best bid and ask, trades, prices, statistics, indicative funding, open interest, candles and funding periods as Bybit has them, read and streamed, a stream being one connection to its product's public endpoint; built as a plugin jar, `-plugin.jar`, that a gateway loads; [CONFORMANCE.md](plurex-provider-imp-bybit/CONFORMANCE.md) |
| [`plurex-provider-imp-valr`](plurex-provider-imp-valr) | the provider plugin for VALR | its REST client; the host: the spot pairs and perpetuals that take orders, and those VALR has made inactive, each on the venue `valr` and with its status, the portfolio's reads, orders and fills, leverage, transactions, and the order and transaction streams; VALR has no position mode. Its venue, `valr`: every spot pair and perpetual VALR lists, with books, trades, the traded and the mark price, statistics, a perpetual's indicative funding, open interest and funding periods, and candles of the traded and the mark price; each stream is one trade socket of its own, and candles are followed as made from trades; a key is taken and not required. Built as a plugin jar, `-plugin.jar`, that a gateway loads for the host and the venue; [CONFORMANCE.md](plurex-provider-imp-valr/CONFORMANCE.md) |
| [`plurex-provider-imp-paper`](plurex-provider-imp-paper) | the provider plugin for paper: the Plurex cloud's paper hosts | each paper host the cloud lists, reached over the API at `app.plurex.io` with the credential a call carried, with a paper account's funds and fees; the venues a host's markets trade on, and each market's venue and status, are the cloud's, and a host or a market sent without them is refused as an answer that cannot be used; nothing is simulated in the gateway; built as a plugin jar, `-plugin.jar`, that holds the provider alone; the cloud does not serve the API at that address yet |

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
