# Conformance

Every exchange works differently. The conformance suite checks that each provider plugin hides those differences
correctly: the plugin must do what the API says, and what its own [capabilities](https://docs.plurex.io/concepts/capabilities)
say. The suite runs against the exchange itself, and places orders there.

| Provider | Conformance status | Details |
|---|---|---|
| `binance` | **Fully covered** | [provider-imp-binance/CONFORMANCE.md](provider-imp-binance/CONFORMANCE.md) |
| `bybit` | **Fully covered** | [provider-imp-bybit/CONFORMANCE.md](provider-imp-bybit/CONFORMANCE.md) |
| `valr` | **Fully covered** | [provider-imp-valr/CONFORMANCE.md](provider-imp-valr/CONFORMANCE.md) |

**Fully covered** means that every check that applies has passed, and that no run that is on record failed.
`./gradlew conformanceStatus` prints this table, and how many commits have changed the code since each run.

## Run the suite

The suite is split into **slices**. A slice is one run: a host or a venue, in one environment, with trading on or off.

```
./gradlew :provider-imp-bybit:bootstrapConformance           # make the files that hold your keys
./gradlew :provider-imp-bybit:conformance                    # list the slices, and how to get each key. Runs nothing
./gradlew :provider-imp-bybit:conformance -Pslice=demo-host  # run one slice
```

> **Use an account kept for testing.** A host's slice cancels every open order on the account. A slice whose name ends
> in `-trade` also makes trades. Never give a key permission to withdraw.

- Keys go in `conformance.demo.env`, `conformance.test.env` and `conformance.prod.env`. Git ignores these files.
- Use the demo or test environment of an exchange where it has one. Market data needs no key.
- Each slice's last result is kept in the plugin's `conformance/` directory.

## Adding a provider plugin

[Write a provider plugin](https://docs.plurex.io/gateway/write-a-provider) says how to write one. To add it to this
repository:

1. Declare its slices and its keys in `<Provider>Conformance.kt`, in the module's test code. Start from
   [Bybit's](provider-imp-bybit/src/test/kotlin/io/plurex/sdk/provider/bybit/live/BybitConformance.kt).
2. Add a `<Provider>LiveConformanceTest` that calls `SliceRuns.run` with them.
3. Add the module to `liveProviders` in [`build.gradle.kts`](build.gradle.kts).
4. Run the slices, and commit their results.
5. Add a `README.md` and a `CONFORMANCE.md` to the module, and a row to the table above.
