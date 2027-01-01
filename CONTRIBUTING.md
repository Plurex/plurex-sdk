# Contributing

This page says what is in the repository, and how to build and test it. To use the SDK, start at the
[README](README.md).

- [Propose a change](#propose-a-change)
- [What is in the repository](#what-is-in-the-repository)
- [Building](#building)

## Propose a change

- **A security problem** is reported in private: see [SECURITY.md](SECURITY.md).
- **A fault or an idea** is [an issue](https://github.com/Plurex/plurex-sdk/issues). For a fault, say which version and
  which client you use, and what you saw. Leave out every API key and secret.
- **A change** is a pull request. For anything larger than a small fix, open an issue first, so that we can agree on it
  before you write it. Every pull request must pass the workflow [Check](.github/workflows/check.yml), and is merged by
  a maintainer.
- **A new exchange** is a provider plugin. [CONFORMANCE.md](CONFORMANCE.md#adding-a-provider-plugin) has the steps of
  adding one here. You can also publish a plugin of your own, from your own repository.
- [AGENTS.md](AGENTS.md) has the rules for the text that users read, and the names we use.

What you contribute is under the [Apache License 2.0](LICENSE), as its section 5 says.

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
| [`provider-fake`](provider-fake) | a plugin for a pretend exchange that exists only in memory. The clients' examples are run against it. It is not released |

- Each provider plugin is built as a jar whose name ends `-plugin.jar`, which the gateway loads from its plugins
  directory.
- The gateway gives each plugin its settings, from the gateway's environment variables named
  `PLUREX_PROVIDER_<PROVIDER>_<SETTING>`.

The asset catalogue:

| Part | What it is |
|---|---|
| [`assets`](assets) | the catalogue: one identifier for an asset on every exchange, and the names each exchange uses |
| [`assets-refresh`](assets-refresh) | the refresh that builds the catalogue from the exchanges' market lists. It is not released |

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

The TypeScript client is not part of the Gradle build either. Build it in
[`gateway-client-typescript`](gateway-client-typescript), with the version of Node.js that its `.nvmrc` names, which
`nvm use` selects:

```
npm ci                         # the dependencies, and the build, test and lint tools
npm run build                  # generate from the API, and compile
npm test                       # test
npm run format && npm run check
npm pack                       # the package, as a .tgz file
node examples/first-calls.ts   # one example, with the client in this directory
```

The Rust client is not part of the Gradle build either. Build it in [`gateway-client-rust`](gateway-client-rust), with
Rust 1.88 or later and [buf](https://buf.build):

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

To run every example of every client, first install the Python client, build the TypeScript client and generate the
Rust client's code, as above, and install the .NET 10 SDK and Go. Then run:

```
.github/scripts/run-examples.sh
```

It starts a gateway whose only provider plugin is [`provider-fake`](provider-fake), so the examples need no API key
and no network. The gateway also has the asset catalogue's plugin. The script gives each example a new gateway, and
fails if any example fails. The check on every pull request runs it.

The documentation shows parts of these examples, each part in every language. `.github/scripts/check-example-parts.py`
checks that the clients have the same examples and mark the same parts.
