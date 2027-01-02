# The parameters of an order

What an order must say, what it can leave out, and what happens then. The contract on this branch has it, and the
gateway, the plugins and the clients do not follow it yet. In the definitions, `+` marks what is new, and `-` what goes.

Today an order must state every parameter. So each parameter that is added breaks every program that submits an order.
With this draft, an order can leave a parameter out where its market describes what then happens.

## Three cases

For each kind of order, a market describes each parameter in one of three ways:

| Case | The market's description | An order that leaves it out |
|---|---|---|
| Not applicable | does not have the parameter | is accepted |
| Required | has the accepted values, and no default | is refused |
| Default | has the accepted values, and a default | takes the default |

## Rules

1. **The default is sent to the host.** The SDK puts it in the order before the order goes out. The description stays
   true if the host changes its own default.
2. **The plugin chooses the default.** It need not be the host's own, and a host that makes an order state the parameter
   can have one too. It is one of the values that the market accepts.
3. **The default is the same on every host, wherever the market accepts it.** The table below has it.
4. **A parameter is required only where no default is safe**, because a wrong guess would trade something else.
5. **The order that comes back says what the host reports**, as it does today. It is never copied from what was sent. So
   a default is read from the market, and not from the order.
6. **A parameter that is added later is never required in a market that took orders without it.** Its default is what
   happened before.
7. **No is always an answer.** `false` is accepted for reduce only and post only, and `none` for leverage, also where
   the parameter is not applicable. So one program can state everything in every market.

## The parameters

Side, size, price, and the price and condition of a trigger have no default anywhere, and are always required.

| Parameter | Default | Where it is not applicable |
|---|---|---|
| `reduce_only` | `false` | spot without positions |
| `post_only` | `false` | |
| `time_in_force` of a limit order | good till cancelled | |
| `time_in_force` of a market order | immediate or cancel | |
| `reference` of a trigger | the last trade | where the host fixes it |
| `leverage` | `none` | contracts, and spot without leverage |
| `position_effect` | see below | spot |

Where a market does not accept the default in the table, the plugin chooses another, and the market's description says
which.

For a limit order that has no time in force, [Bybit](https://bybit-exchange.github.io/docs/v5/order/create-order) and
[Kraken](https://docs.kraken.com/api-reference/trading/add-order) take good till cancelled, and [Binance
spot](https://github.com/binance/binance-spot-api-docs/blob/master/rest-api.md) refuses the order. Here all three take
good till cancelled.

**Position effect** depends on the account, and not only on the market. In hedging mode an order must say whether it
opens or closes, and in netting mode it need not. A market's description cannot say which mode an account is in. So
this is a rule of the parameter itself, and it has no default.

## In the API

```diff
+// A parameter that is yes or no. Where a market does not have it, only false is accepted.
+message OrderFlagSpec {
+  // What an order that leaves it out takes; absent when an order must state it.
+  optional bool default = 1;
+}

+message LimitOrderTifSpec {
+  repeated LimitOrderTif supported_values = 1;
+  // One of the supported values; absent when an order must state it.
+  optional LimitOrderTif default = 2;
+}

+message MarketOrderTifSpec {
+  repeated MarketOrderTif supported_values = 1;
+  optional MarketOrderTif default = 2;
+}

 message LimitOrderOptionSupport {
-  bool supports_reduce_only = 1;
-  repeated LimitOrderTif supported_time_in_force = 2;
-  bool supports_post_only = 3;
+  // Absent when it is not applicable. So are the others.
+  optional OrderFlagSpec reduce_only = 5;
+  LimitOrderTifSpec time_in_force = 6;
+  optional OrderFlagSpec post_only = 7;
   bool supports_position_effect = 4;
 }

 message MarketOrderOptionSupport {
-  bool supports_reduce_only = 1;
-  repeated MarketOrderTif supported_time_in_force = 2;
+  optional OrderFlagSpec reduce_only = 4;
+  MarketOrderTifSpec time_in_force = 5;
   bool supports_position_effect = 3;
 }

 message TriggerReferencePricePolicy {
   ...
   message UserSelectable {
     repeated TriggerReferencePrice prices = 1;
+    // One of the prices; absent when an order must state it.
+    optional TriggerReferencePrice default = 2;
   }
 }
```

In `NewOrder`, the rule `required` goes from `reduce_only`, `post_only` and both kinds of `time_in_force`. An order
that is sent today stays valid.

Leverage is described in [margin-api.md](margin-api.md), and its default is in the market's `OrderChoice`.

## Only the order types that the host has

A market lists an order type only where the host has it. A plugin never makes one type out of another, because it would have
to choose a price that the trader did not.

Hyperliquid has no market order. Its own library sends a limit order that fills at once or is cancelled, 5% from the middle
price. So its markets list no market order, and a trader sends a limit order with `IOC` and a price of their own. A trigger
at market there must also carry a limit price, which `TriggerMarket` has no place for. So that type is not listed either,
and a trader sends a trigger limit order.

## Orders for the day

Shares trade in days, and most orders for them last for one. `DAY` is a time in force of limit orders and of market orders.

- On a market for shares `DAY` is the default, for both. The usual defaults are refused there: `IOC` for a market order, and
  `GTC` for part of a share.
- A market order with `DAY` that is sent while the market is closed waits for the next open. So a market order is not always
  immediate.
- An order has `expires_at` where the host gives an end time. Alpaca ends a `GTC` order after 90 days.
- Orders for the opening and the closing auction are left out.
- Not settled: Alpaca also takes `GTC` on a market order, which `MarketOrderTif` cannot say.

A limit order has `extended_hours`: whether it may also trade outside regular hours. The default is `false`, and it does not
apply on a market that has no such hours.

## An accepted order, and a limit on calls

- `Order.created_at` is optional. Some exchanges answer a submit with an ID and no time. To require the time would mean a
  second call, and if that failed, an error for an order that is working.
- `RATE_LIMITED` does not tell a program to hold back a cancel. Hyperliquid can refuse new orders and still take cancels.

## Price steps

The step between two prices can depend on the price. So a market has a list of steps, each with the price that it is from:

| Market | From | Increment |
|---|---|---|
| BTC on Binance | 0 | 0.1 |
| A share on Alpaca | 0 | 0.0001 |
| | 1 | 0.01 |
| BTC on Hyperliquid | 0 | 0.1 |
| | 10000 | 1 |

```diff
+message PriceStep {
+  string from = 1;
+  string increment = 2;
+}

 message PriceConstraints {
-  string increment = 1;
+  repeated PriceStep steps = 2;
 }
```

- An order takes the step of its own price, and not of the market's price now.
- The price of a trigger has the same list, and so has a venue's order book.
- Hyperliquid's own rule is five significant figures, a limit of decimals, and any whole number. As steps it is exactly the
  same: 540,000 prices were compared, and none differed.
- Each client has a helper that gives the nearest valid price.

## Orders of other kinds

An account can hold orders that were placed in the exchange's own app, of kinds that the API has no form for: a trailing
stop, a TWAP, an iceberg, a bracket, or a stop that closes the whole position. Each is listed as `Other`, with the host's
own name for its kind, and its size and price where there are any.

- It is never left out of a list or a stream, and never shown as a kind that it is not.
- It can be cancelled, and cannot be submitted. A kind that can be submitted gets a form of its own, one at a time.
- An order in several markets, such as an option order with several legs, does not fit and is left out. Options are not
  traded through the API.

Today Binance's plugin shows a trailing stop as a market order, and VALR's leaves out a kind that it does not know.

## In the SDK

`Market.requireAccepts(order)` checks an order against its market before it is sent. It takes on the defaults too: it
returns the order with each one put in, or refuses it. So no plugin works out a default for itself.

In the conformance suite, a check submits an order without the parameter and one with the default stated, and compares
the two orders.

## Not checked yet

- Which markets do not accept a default in the table. Shares on Alpaca are one place to look.
- Whether a host refuses a `false` that is sent where the parameter is not applicable. A plugin then leaves it out.
