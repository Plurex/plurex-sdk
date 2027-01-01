# Bybit: conformance

**Fully covered.** [CONFORMANCE.md](../CONFORMANCE.md) says what that means and how to run the suite. To list the slices
and how to get each key:

```
./gradlew :provider-imp-bybit:conformance
```

Orders and market data were tested on `prod`, which has real funds. Orders can also be tested on `demo` and `test`.
Market data cannot be tested on `demo`, which has no public streams.

The last result of each slice is in [`conformance/`](conformance/).

## What is open

- A trade was once seen at a price that did not fit the market's price increment:
  [issue 26](https://github.com/Plurex/plurex-sdk/issues/26).
