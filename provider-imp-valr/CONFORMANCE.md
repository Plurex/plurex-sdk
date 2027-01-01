# VALR: conformance

**Fully covered.** [CONFORMANCE.md](../CONFORMANCE.md) says what that means and how to run the suite. To list the slices
and how to get each key:

```
./gradlew :provider-imp-valr:conformance
```

Orders and market data were tested on `prod`, which has real funds. VALR has no other environment.

The last result of each slice is in [`conformance/`](conformance/).

## What the runs showed

- VALR lists an order that was cancelled with nothing traded among the closed orders. How long it does so is not known.
- A fee or a profit in a perpetual names no market, order or position.
- VALR gives the leverage of a perpetual only while the perpetual is active, so the plugin declares none for the others.
