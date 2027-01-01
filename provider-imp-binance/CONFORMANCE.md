# Binance: conformance

**Fully covered.** [CONFORMANCE.md](../CONFORMANCE.md) says what that means and how to run the suite. To list the slices
and how to get each key:

```
./gradlew :provider-imp-binance:conformance
```

| Environment | Tested there |
|---|---|
| `test`, the Spot Test Network | orders on spot |
| `demo`, Demo Trading | orders on spot and futures, and the market data of futures |
| `prod`, Binance | market data |

The last result of each slice is in [`conformance/`](conformance/).

## What the runs showed

Binance's documentation does not say these things about trigger orders in futures markets, which it calls algo orders:

- The matching engine often reports the triggered order and its fills before the algo service reports the trigger. The
  engine's report names the algo order, in its field `si`.
- The triggered order has the client order ID of the algo order.
- A read of an algo order that was just accepted can fail with `-2013`, as if it did not exist. The plugin reads it
  again.
- A read of an unknown algo order fails with `-2013`. A cancel of an unknown or closed one fails with `-2011`.
- A second open algo order with the same client order ID is refused with `-4116`.
- Margin is not checked when an algo order is placed.

And about positions:

- Binance can lower a market's maximum leverage below the leverage an account already has in it.
- In a hedged market, a long and a short position can share one liquidation price.

## What is open

- Until a call with an API key reads or sets a futures market's leverage, the plugin gives its maximum as 150, the
  highest of any market. Binance gives each market's own maximum only to a signed request.
