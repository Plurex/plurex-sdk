# Contributing

- **Found a fault, or have an idea?** Open [an issue](https://github.com/Plurex/plurex-sdk/issues). For a fault, say
  which version and client you use, and what you saw. Leave out every API key and secret.
- **Found a security problem?** Report it in private: see [SECURITY.md](SECURITY.md).
- **Want to change something?** Open a pull request. For more than a small fix, open an issue first so that we can agree
  on it.
- **Want to add an exchange?** See [Adding a provider plugin](CONFORMANCE.md#adding-a-provider-plugin). You can also
  publish a plugin from your own repository.

What you contribute is under the [Apache License 2.0](LICENSE). [AGENTS.md](AGENTS.md) has the rules for the text that
users read.

## What is in the repository

| Directory | What it is |
|---|---|
| [`gateway-api`](gateway-api) | the API, as `.proto` files |
| [`gateway`](gateway) | the gateway |
| `gateway-client-<language>` | the clients |
| [`provider`](provider) | the interfaces that a provider plugin implements |
| `provider-lib-<what>` | code that plugins share |
| `provider-imp-<exchange>` | the provider plugins |
| [`provider-conformance`](provider-conformance) | the [conformance suite](CONFORMANCE.md) |
| [`provider-fake`](provider-fake) | a pretend exchange, which the examples are tested against |
| [`assets`](assets), [`assets-refresh`](assets-refresh) | the [asset catalogue](assets/README.md), and the tool that updates it |
| [`gateway-extension`](gateway-extension), [`gateway-extension-assets`](gateway-extension-assets) | the interface for a plugin that adds calls to the gateway, and the one that serves the asset catalogue |

## Building

The gateway, the plugins and the Kotlin client need JDK 17:

```
./gradlew build          # generate the code, build and test
./gradlew ktfmtFormat    # format the Kotlin
```

`provider/api` and `gateway-extension/api` hold the interface that plugins are built against, and a build fails when the
code no longer matches it. If you meant to change the interface, run `./gradlew updateKotlinAbi` and commit the result.

Build each of the other clients in its own directory. All but Go need their code generated first, which these commands
do.

Python, with Python 3.11 or later:

```
pip install --group dev && pip install -e .
pytest
ruff format . && ruff check .
```

TypeScript, with the version of Node.js that `nvm use` selects:

```
npm ci && npm run build
npm test
npm run format && npm run check
```

C#, with the .NET 10 SDK:

```
dotnet test --project tests/Plurex.Tests
dotnet tool restore && dotnet csharpier format .
```

Rust, with Rust 1.88 or later and [buf](https://buf.build):

```
cargo run --manifest-path generate/Cargo.toml
cargo test
cargo fmt && cargo clippy --all-targets
```

Go, with Go 1.26 or later. If you changed the API, run `go generate .` first, which needs buf, and commit the result:

```
go vet ./... && go test ./...
```

With all of the clients built, this runs every example against a pretend exchange. It needs no API key:

```
.github/scripts/run-examples.sh
```
