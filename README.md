# The Plurex SDK

Plurex is one trading API for many exchanges and brokers. You write your program against the API once. It then trades
on every exchange that has a provider plugin, and you write no code for any single exchange. A provider plugin is the
code that connects a gateway to one exchange.

The API is a gRPC API, defined in `.proto` files that we call the contract. It is served in two places:

- **The gateway**, which you run on your own machine, for your real exchange accounts.
- **Plurex Cloud**, which we run at `app.plurex.io`, for paper trading on models of real exchanges.

This repository is the Plurex SDK: the contract, the gateway, the provider plugins for Binance, Bybit, VALR and paper
trading, clients for Python, TypeScript, C#, Go, Rust and Kotlin, and the conformance suite that every plugin is
checked against. It is for people who write their own trading programs.

- **Your keys stay with you.** Each call carries its own credential: an API key, its secret and the ID of the provider
  the key is held with, such as `bybit`. The gateway keeps none, and your exchange keys are never sent to Plurex Cloud.
- **Each exchange says how it differs.** Exchanges differ in the orders they accept, how you look up an order later,
  what their streams report and which settings you can change. Each exchange, and each of its markets, says what it
  supports. What it says is called its capabilities. Your program reads the capabilities and branches on them.
- **You call a paper account in the same way as a real one.** The difference is the credential: its provider chooses
  the exchange or the paper model of one, and its key chooses the account.

## A first call

You need Docker, and Python 3.11 or later. In a checkout of this repository, start a gateway:

```
docker compose up
```

In another terminal, install the Python client and run the example:

```
pip install plurex
python gateway-client-python/examples/first_calls.py
```

The example needs no API key. It lists the gateway's hosts and venues, which are explained after the output. Then it
makes a call that fails, and reads the error:

```
Hosts:
  binance (takes the API keys of binance)
  bybit (takes the API keys of bybit)
  valr (takes the API keys of valr)
Venues:
  binance
  bybit
  valr
Listing the markets of no-such-host failed: NOT_FOUND: This gateway offers no host no-such-host
This gateway has no host with that ID.
```

- A **host** is the exchange or broker that holds an account and executes its orders.
- A **venue** is where a market trades and its price forms. You read market data from it. An exchange is often both a
  host and a venue.
- A **provider** is the company a key is held with, such as Bybit, and the ID that names it.
- A **paper host** is a host that Plurex Cloud serves for paper trading, modelled on a real exchange. The gateway asks
  Plurex Cloud for the paper hosts when it starts. Once Plurex Cloud answers, the list of hosts also has them, such as
  `bybit-paper`. Until it answers, the call that fails reports `UNAVAILABLE` in place of `NOT_FOUND`.

The current version is 0.10.0.

To do the same from source, you need JDK 17 in place of Docker:

```
./gradlew :gateway:installDist :gateway:installPlugins
PLUREX_GATEWAY_PLUGINS=gateway/build/install/plugins gateway/build/install/plurex-gateway/bin/plurex-gateway
```

```
pip install -e gateway-client-python
python gateway-client-python/examples/first_calls.py
```

Next, call your own account. [The Python client](gateway-client-python/README.md) shows how to send a credential and
read an error. The [gateway quickstart](https://docs.plurex.io/quickstart/gateway) shows how to read an order book
and an account's wallets. A call with an API key that you made at the exchange itself, and not in its `demo` or
`test` environment, is a call on your real account.

## The exchanges

Each exchange's plugin adds the exchange to a gateway twice: as a host, for your account there, and as a venue, for
its market data.

| Provider | Orders on | Environments | Recorded conformance |
|---|---|---|---|
| `binance` | spot, and the perpetuals of USDⓈ-M and COIN-M | `prod`, `demo`, `test` | Fully covered. The venue and the host have passed every check that applies. [Record](provider-imp-binance/CONFORMANCE.md) |
| `bybit` | spot, and the linear and inverse perpetuals | `prod`, `demo`, `test` | Fully covered. The venue and the host have passed every check that applies. [Record](provider-imp-bybit/CONFORMANCE.md) |
| `valr` | spot and perpetuals | `prod` | Fully covered. The venue and the host have passed every check that applies. [Record](provider-imp-valr/CONFORMANCE.md) |

- **Environments.** `prod` is the exchange itself, with real funds. `demo` has pretend funds, with the prices, order
  books and rules of `prod`. `test` has pretend funds, on a separate exchange with its own order books.
- A plugin uses `prod` unless you set `PLUREX_PROVIDER_<PROVIDER>_ENV`, such as `PLUREX_PROVIDER_BYBIT_ENV=demo`. Use
  an API key that you made in that environment.
- Binance's `prod` and `demo` have spot and the perpetuals. Its `test` has spot alone, because Binance's test network has
  no futures.
- Bybit's `demo` has no public streams, so its venue cannot open a stream there.
- Bybit lists an order that closed with nothing traded for 24 hours, and only when it was placed in the last 7 days. After
  that, read the order by its ID. Each market says whether its closed orders list such an order never or
  temporarily, in `untraded_closed_orders_listed`.
- VALR does not say which order a fee or a profit in a perpetual belongs to. Such a transaction has no `order_id` and no
  `instrument`.
- The venues of Binance and Bybit also give market data for the dated futures.
- The provider plugin for Binance does not show everything in your account. It leaves out orders and positions in dated
  futures. You can see these on Binance's own site.
- When you cancel every open order of a Binance account, the orders in dated futures are cancelled too.
- A trigger order in a Binance futures market keeps its order ID when it triggers. Use that ID to read the order, to
  cancel it and to list its fills. Binance gives the triggered order a second ID, which you can also use. You see the
  second ID in these cases:
  - **The fills of a market:** always.
  - **The closed orders of a market:** when the order was placed before the time the listing starts from, or when it was
    placed and triggered in different seven-day periods. The periods are counted back from the end of the listing.
  - **The open orders:** when the order waited for more than seven days and the gateway was not told what it became. The
    gateway is told when an order stream is open as the order triggers, or when you read the order by its first ID. It
    also happens when Binance does not yet say what the order became. An order stream that starts with the second ID
    goes on using it.
- Each listing gives an order once. An order stream reports the fills of an order under one ID only. If the stream has
  already used the second ID, it reports the first ID as cancelled with nothing traded.
- **Recorded conformance** says which checks of the conformance suite a plugin has passed against its exchange, in any
  environment, in runs that are on record. "Gaps" means that at least one check that applies has no recorded pass. Each
  record lists every gap and what would close it.
  [CONFORMANCE.md](CONFORMANCE.md) says what the suite checks and why.
- What a host, a venue or a market supports can change. Read it from the gateway, not from this page.
  [Capabilities](https://docs.plurex.io/concepts/capabilities) says how.

**Paper trading.** The provider plugin for paper trading adds the paper hosts of Plurex Cloud to a gateway. A paper
host behaves as a real exchange does: `bybit-paper` is modelled on `bybit`. Its markets trade on the venue of that
exchange, so their market data is the exchange's own. A paper account needs a paper API key, which you make at
[app.plurex.io](https://app.plurex.io). A paper API key starts with `plxp_`. A program can also call Plurex Cloud
directly, at `app.plurex.io:443`, with no gateway.

## The clients

Your program is written against the API and nothing else. Each client here is a thin layer over the code generated
from the contract. It sends your credential with each call on an account. When a call fails, it reads the
error that the call carries. The gateway checks each request.

| Language | Package | Where |
|---|---|---|
| Python | `plurex`, installed with `pip install plurex` | [`gateway-client-python`](gateway-client-python/README.md) |
| TypeScript | `@plurex/sdk`, installed with `npm install @plurex/sdk` | [`gateway-client-typescript`](gateway-client-typescript/README.md) |
| C# | `Plurex`, installed with `dotnet add package Plurex` | [`gateway-client-csharp`](gateway-client-csharp/README.md) |
| Go | `github.com/plurex/plurex-sdk/gateway-client-go`, added with `go get` | [`gateway-client-go`](gateway-client-go/README.md) |
| Rust | `plurex`, added with `cargo add plurex` | [`gateway-client-rust`](gateway-client-rust/README.md) |
| Kotlin | `io.plurex.sdk:gateway-client-kotlin` | [`gateway-client-kotlin`](gateway-client-kotlin), and [Clients](https://docs.plurex.io/gateway/clients#the-kotlin-client) in the documentation |

Each client has examples: programs that read markets, place orders, read an account and follow streams. They are in
[`gateway-client-python/examples`](gateway-client-python/examples),
[`gateway-client-typescript/examples`](gateway-client-typescript/examples),
[`gateway-client-csharp/examples`](gateway-client-csharp/examples),
[`gateway-client-go/examples`](gateway-client-go/examples),
[`gateway-client-rust/examples`](gateway-client-rust/examples) and
[`gateway-client-kotlin/examples`](gateway-client-kotlin/examples), the same programs in each. The documentation's
examples are copied from them.

For any other language that gRPC supports, generate a client from the contract with [buf](https://buf.build). The
contract is in [`gateway-api/src/main/proto`](gateway-api/src/main/proto). Take it from the release tag of the version
your gateway runs. [Clients](https://docs.plurex.io/gateway/clients) has the `buf.gen.yaml` for each language.

## Write a provider plugin

Anyone can add an exchange or a broker to a gateway by writing a provider plugin. It is a Kotlin jar.

1. **Implement the interfaces** in [`provider`](provider): `ExecutionHost` for accounts and orders, `ExecutionVenue`
   for market data, or both. A host and a venue describe themselves without calling the exchange. Each loads its
   markets when the gateway calls its `refreshMarkets`.
2. **Offer them through a `Provider`, and make it in a `ProviderFactory`.** The factory is given the plugin's settings,
   and the proxies its connections must use, if there are any. The plugin reads no environment variable of its own.
   Name the factory in the file `META-INF/services/io.plurex.sdk.execution.ProviderFactory`.
3. **Use the shared libraries** you need: [`provider-lib-json`](provider-lib-json),
   [`provider-lib-http`](provider-lib-http), [`provider-lib-ws`](provider-lib-ws) and
   [`provider-lib-grpc`](provider-lib-grpc). `exchangeHttpClient`, in `provider-lib-http`, makes a client that uses the
   proxies you are given and never sends a request twice.
4. **Pass the conformance suite**, in [`provider-conformance`](provider-conformance). It runs your host and your venue
   against the exchange itself. It checks that they do what the API says, and what their own capabilities declare.
5. **Build the plugin jar**, whose name ends `-plugin.jar`, and put it in the gateway's plugins directory.

The whole of a plugin around its host and its venue is this:

```kotlin
class MyProviderFactory : ProviderFactory {
  override val providerId = "my-exchange"

  override fun create(settings: ProviderSettings, proxies: ProxySelector?): Provider =
      MyProvider(MyClient(settings["rest url"] ?: "https://api.my-exchange.com", exchangeHttpClient(proxies)))
}

class MyProvider(private val client: MyClient) : Provider {
  private val markets = MarketCatalogue(load = client::markets)

  override suspend fun hosts() = listOf(MyExecutionHost(client, markets))

  override fun close() {
    markets.close()
    client.close()
  }
}
```

A user of the gateway sets the setting `rest url` as `PLUREX_PROVIDER_MY_EXCHANGE_REST_URL`.

For more detail:

- [Write a provider plugin](https://docs.plurex.io/gateway/write-a-provider), in the documentation: what a plugin is,
  what each library gives it and how the suite is run.
- [CONFORMANCE.md](CONFORMANCE.md): what the suite demands and why, how it is run and where its keys are kept, and the
  steps of [adding a provider plugin](CONFORMANCE.md#adding-a-provider-plugin) to this repository.
- [CONFORMANCE_TEMPLATE.md](provider-conformance/CONFORMANCE_TEMPLATE.md): the layout of a plugin's own conformance
  record.
- The plugins in this repository are examples to read. Start with [`provider-imp-bybit`](provider-imp-bybit): Bybit has
  one API, one key and one account.

## The asset catalogue

Each exchange names assets its own way. Binance calls the Beam token `BEAMX` and Bybit calls it `BEAM`. `CAT` is a
coin on Bybit and a contract on the shares of Caterpillar on Binance.

A gateway does not change these names. Each host gives its markets, balances, orders and fills under its own names
for assets, and takes them the same way. A program that works across hosts asks the asset catalogue which of those
names are one asset. The catalogue gives each crypto asset and fiat currency one identifier that means the same on
every exchange, and records the names each exchange uses for it.

- We maintain it, from the market lists of every exchange that has a provider plugin here.
- A gateway serves it as `AssetService` when it has the asset catalogue's plugin, which the `-all` image holds. The
  service has four calls: find the asset a host's name stands for, find the name a host uses for an asset in markets
  of one instrument type, read one asset, and list every asset.
- A name is matched to an asset only where we have confirmed which asset it is on that exchange.
- It is also released as the jar `io.plurex.sdk:assets`, with the catalogue inside it and nothing to configure, for a
  program on the JVM that reads it without a gateway.

[`assets/README.md`](assets/README.md) says why it is needed, what an identifier is, what is left out, how to ask a
gateway and how the catalogue is kept up to date.

## What is in the repository

The gateway:

| Part | What it is |
|---|---|
| [`gateway-api`](gateway-api) | the contract, as `.proto` files: what your program is written against |
| [`gateway`](gateway) | the gateway: one container that stores nothing and serves the API through its plugins |
| [`gateway-extension`](gateway-extension) | what a plugin that adds its own calls to a gateway's API is written against. Such a plugin is not a provider plugin |
| [`gateway-extension-assets`](gateway-extension-assets) | the asset catalogue's plugin, which adds `AssetService` to a gateway's API, and the service itself, `AssetServer`, for anything else that offers hosts by the contract |
| [`gateway-client-csharp`](gateway-client-csharp) | the C# client, the package `Plurex` |
| [`gateway-client-go`](gateway-client-go) | the Go client, a module of that name |
| [`gateway-client-kotlin`](gateway-client-kotlin) | the Kotlin client |
| [`gateway-client-python`](gateway-client-python) | the Python client, the package `plurex` |
| [`gateway-client-rust`](gateway-client-rust) | the Rust client, the crate `plurex` |
| [`gateway-client-typescript`](gateway-client-typescript) | the TypeScript client, the package `@plurex/sdk` |

Provider plugins:

| Part | What it is |
|---|---|
| [`provider`](provider) | what a plugin is written against: `ExecutionHost`, `ExecutionVenue` and the types they use |
| [`provider-conformance`](provider-conformance) | the conformance suite, for a host and for a venue |
| `provider-lib-<what>` | code that plugins share: [`-json`](provider-lib-json), [`-ws`](provider-lib-ws), [`-http`](provider-lib-http), [`-grpc`](provider-lib-grpc) |
| [`provider-imp-binance`](provider-imp-binance) | the plugin for Binance |
| [`provider-imp-bybit`](provider-imp-bybit) | the plugin for Bybit |
| [`provider-imp-valr`](provider-imp-valr) | the plugin for VALR |
| [`provider-imp-paper`](provider-imp-paper) | the plugin for paper trading: gives the gateway the paper hosts of Plurex Cloud |
| [`provider-fake`](provider-fake) | a plugin for an exchange that is not there, held in memory. The clients' examples are run against it. It is not released |

- Each provider plugin is built as a jar whose name ends `-plugin.jar`, which the gateway loads from its plugins
  directory.
- The gateway gives each plugin its settings, from the gateway's environment variables named
  `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`.
- Binance is split into the components `spot`, `usdm` and `coinm`, each with its own account.
  `PLUREX_PROVIDER_BINANCE_COMPONENTS` names the ones the plugin uses, separated by commas. If it is not set, the
  plugin uses every component the environment has.

The asset catalogue:

| Part | What it is |
|---|---|
| [`assets`](assets) | the catalogue: one identifier for an asset on every exchange, and the names each exchange uses |
| [`assets-refresh`](assets-refresh) | the refresh that builds the catalogue from the exchanges' market lists. It is not released |

## What the gateway does and does not do

- It places your orders with your own exchange keys, which pass through nobody else's server.
- It passes an exchange's market data through to you over your own connection, and does not keep or share any of it.
- It makes no decision about an order. You choose the host, the account and every parameter.
- Nobody but you can reach it, configure it, update it or switch it off.
- It stores nothing and sends no telemetry.
- It contacts Plurex Cloud only for paper trading, and only when the provider plugin for paper trading is loaded:
  - When it starts, it asks Plurex Cloud for the list of paper hosts. That request carries no key.
  - When your program calls a paper host, it passes the call on to Plurex Cloud, with the paper API key the call
    carried.
  - A paper host accepts only a paper API key. The gateway refuses a call with any other key before anything leaves
    the gateway.

## Starting a gateway

The gateway is published as two images:

- `ghcr.io/plurex/gateway:<version>-all` holds the provider plugins for Binance, Bybit, VALR and paper trading, and the
  asset catalogue's plugin, so it needs nothing else to start.
- `ghcr.io/plurex/gateway:<version>` holds no plugin. You mount the plugin jars you want at `/plugins`.

[`compose.yaml`](compose.yaml) starts a gateway from the `-all` image:

```
docker compose up
```

- Your program connects to `localhost:7070`. The port is published only to your own machine.
- No key is set anywhere. Each call carries its own.
- A client can use gRPC keepalive to notice a connection that has gone silent. The gateway accepts a ping every ten
  seconds.
- To choose an exchange's environment, set its variable, such as `PLUREX_PROVIDER_BYBIT_ENV=demo`, before you run the
  command. `compose.yaml` passes on that variable for Binance, Bybit and VALR, and no other setting.

A gateway started from the `-all` image calls Plurex Cloud, because it holds the provider plugin for paper trading.
A gateway without that plugin never calls Plurex Cloud. To run such a gateway, use the
`ghcr.io/plurex/gateway:<version>` image and mount the plugins you want, without the plugin for paper trading.

To choose the plugins yourself, download each jar and its checksum from the GitHub release. Check each jar against
its checksum. Then run the image that holds no plugin, with the directory mounted at `/plugins`:

```
mkdir plugins && cd plugins
curl -LO https://github.com/Plurex/plurex-sdk/releases/download/0.10.0/plurex-provider-imp-bybit-0.10.0-plugin.jar
curl -LO https://github.com/Plurex/plurex-sdk/releases/download/0.10.0/plurex-provider-imp-bybit-0.10.0-plugin.jar.sha256
sha256sum -c plurex-provider-imp-bybit-0.10.0-plugin.jar.sha256
cd ..
docker run --rm -p 127.0.0.1:7070:7070 -v "$PWD/plugins:/plugins:ro" ghcr.io/plurex/gateway:0.10.0
```

The gateway ignores the `.sha256` files in the directory. To add a plugin to the `-all` image, mount its jar as a
file in `/plugins`.

## Lists of markets

The gateway reads each exchange's list of markets when it starts. It adds the exchange's host and venue only once it
has the list, so your first call does not wait for it. This usually takes a few seconds. The gateway waits up to 15
seconds for the lists before it takes calls.

After that, the gateway reads each list again every hour, in the background. Your calls do not wait for this.

There is one exception. A call may find an order or a position in a market that is not in the list, for example a
market the exchange has just added. The gateway then asks the exchange about that market, and the call waits for the
answer. If the exchange does not know the market either, the call fails with `UPSTREAM_FAILURE` and names the market.

## When a provider cannot be reached

A gateway does not need every provider to be reachable, either when it starts or later.

- It starts, and serves the hosts and venues of the providers it can reach. Its health check passes.
- For each provider plugin that cannot list its hosts yet, it prints a line on standard error. The line names the
  plugin and gives the reason. The gateway prints it once, and again only if the reason changes:

  ```
  The provider plugin plurex-provider-imp-paper-0.10.0-plugin.jar cannot list its hosts yet and will be asked again: UNAVAILABLE: Plurex Cloud cannot be reached at app.plurex.io:443
  ```

- It asks that plugin again after one second, then after longer waits, never more than one minute apart. When the plugin
  answers, the gateway adds the plugin's hosts to its list of hosts and prints them. You do not need to restart
  anything.
- Until then, that plugin's hosts are not in the gateway's list of hosts. A call for a host or a venue that is not
  listed, or with a credential whose provider has no host listed, fails with `UNAVAILABLE`. The error message names
  the plugin that is not ready. Once every plugin has answered, such a call fails with `NOT_FOUND` instead.
- If a provider whose hosts are listed cannot be reached later, a call to it fails with `UNAVAILABLE`. If the
  provider does not answer in time, the call fails with `UPSTREAM_TIMEOUT`. A stream ends with `UNAVAILABLE`. Calls
  to other providers are not affected. When the provider can be reached again, make the call again. For a stream,
  read the current state and then open the stream again.
- If the gateway cannot read an exchange's list of markets again, it keeps using the list it has and keeps trying. It
  waits a minute at most between tries. Once the list is two hours old, a call that needs it fails with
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

The C# client is not part of the Gradle build either. Build it in
[`gateway-client-csharp`](gateway-client-csharp), with the .NET 10 SDK:

```
dotnet test --project tests/Plurex.Tests    # generate from the API, build and test
dotnet tool restore                         # the formatter
dotnet csharpier format .
dotnet pack src/Plurex -o dist              # the package, in dist/
dotnet run examples/FirstCalls.cs           # one example, with the client in this directory
```

Nor is the TypeScript client. Build it in [`gateway-client-typescript`](gateway-client-typescript), with the version of
Node.js that its `.nvmrc` names, which `nvm use` selects:

```
npm ci                         # the dependencies, and the build, test and lint tools
npm run build                  # generate from the API, and compile
npm test                       # test
npm run format && npm run check
npm pack                       # the package, as a .tgz file
node examples/first-calls.ts   # one example, with the client in this directory
```

Nor is the Rust client. Build it in [`gateway-client-rust`](gateway-client-rust), with Rust 1.88 or later and
[buf](https://buf.build):

```
cargo run --manifest-path generate/Cargo.toml   # generate from the API
cargo test
cargo fmt && cargo clippy --all-targets
cargo run --example first_calls                 # one example, with the client in this directory
```

The code of these four clients is generated from the API when the package is built, and is not committed.

The Go client is in [`gateway-client-go`](gateway-client-go). Go reads a module from the repository, so its generated
code is committed. When the API changes, generate it again with [buf](https://buf.build) and commit it:

```
go generate .                      # generate from the API
go vet ./... && go test ./...      # lint and test
go -C examples run ./first_calls   # one example, with the client in this directory
```

To run every example of every client, with the Python client installed and the TypeScript client built as
above, the Rust client's code generated, the .NET 10 SDK and Go:

```
.github/scripts/run-examples.sh
```

It starts a gateway whose only provider plugin is [`provider-fake`](provider-fake), so the examples need no API key
and no network. The gateway also has the asset catalogue's plugin. It gives each example a new gateway, and it fails
if any example fails. The check on every pull request runs it.

The documentation shows parts of these examples, each part in every language. `.github/scripts/check-example-parts.py`
checks that the clients have the same examples and mark the same parts.

## Releasing

To make a release, run the Release workflow by hand on `main`, and choose patch, minor or major. The workflow builds
everything at the next version, pushes the tag, publishes to each place and creates the GitHub release. If a run fails
after it pushed the tag, that version is used up: run the workflow again and it makes the next one.

Every release publishes these:

- Every module except the gateway, as a jar in group `io.plurex.sdk`, to a Maven repository that only Plurex can read.
  Each jar comes with its sources, and with its test fixtures if it has any. It also comes with a javadoc jar, which
  holds only a note that says where the documentation is. A provider plugin, and the asset catalogue's plugin, also has
  a plugin jar, `-plugin.jar`.
- The gateway, as the container image `gateway`, to a registry that only Plurex can read. The image has two tags.
  `<version>` holds no plugin. `<version>-all` holds the provider plugins for Binance, Bybit, VALR and paper trading,
  and the asset catalogue's plugin.
- The plugin jar of each provider plugin and of the asset catalogue's plugin, each with its SHA-256 checksum,
  attached to the GitHub release.
- The C# client, as the package `Plurex.<version>.nupkg` with its SHA-256 checksum, attached to the GitHub release.
- The TypeScript client, as the package `plurex-sdk-<version>.tgz` with its SHA-256 checksum, attached to the GitHub
  release.
- The Go client, as the module `github.com/plurex/plurex-sdk/gateway-client-go`. A second tag on the same commit,
  `gateway-client-go/v<version>`, publishes it.
- The jars again, as one archive laid out as a Maven repository, `plurex-sdk-maven-<version>.zip`, with its SHA-256
  checksum, attached to the GitHub release.

A release can also publish to seven public places. Each place has a switch, which is a variable of the GitHub
environment `release`. A release publishes to a place only when its variable is set to `true`.

| Variable | What is published | Where |
|---|---|---|
| `PUBLISH_GHCR` | the gateway's image, under both tags | `ghcr.io/plurex/gateway` |
| `PUBLISH_MAVEN_SITE` | the jars, without the plugin jars | the Maven repository `https://maven.plurex.io`, in group `io.plurex.sdk` |
| `PUBLISH_MAVEN_CENTRAL` | the same jars, signed. This switch is not in use | Maven Central, in group `io.plurex.sdk` |
| `PUBLISH_PYPI` | the Python client, as the package `plurex` | PyPI |
| `PUBLISH_NUGET` | the C# client, as the package `Plurex` | NuGet, by the account that the variable `NUGET_USER` names |
| `PUBLISH_NPM` | the TypeScript client, as the package `@plurex/sdk` | npm |
| `PUBLISH_CRATE` | the Rust client, as the crate `plurex` | crates.io |

`https://maven.plurex.io` is a GitHub Pages site. The workflow Maven site makes all of it again from the archives that
the GitHub releases hold. A release starts it, and it can be run by hand if it failed.

The summary of a run says which switches were on and lists what the run published. The two files of the Python package,
the sdist and the wheel, are also kept with the run as the artifact `python-package`, the C# package as
`csharp-package`, the TypeScript package as `typescript-package` and the Rust crate as `rust-crate`.

To try a release without using up its version, tick `prerelease` when you start the workflow. The version is then the
next version followed by `-rc.` and a number that counts up from 1, such as `0.6.0-rc.1`. The Python package writes the
same version as `0.6.0rc1`. A pre-release is published to the same places as a release, by the same switches. Its GitHub
release is marked as a pre-release and is not shown as the latest. On npm it has the tag `next`, so
`npm install @plurex/sdk` does not install it.

A version can be published only once. Maven Central, PyPI, NuGet, npm and crates.io keep a version for good, so a
release publishes to them last. When its switch is on, Maven Central checks the jars before anything is published
anywhere. If it refuses them, the release publishes nothing.

`./gradlew publishToMavenLocal` puts the jars in your local Maven repository, at a version that no release can have.

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Plurex Technologies Ltd; see [NOTICE](NOTICE).
