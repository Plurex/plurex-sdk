# The parameters of an order

What an order must say, what it can leave out, and what happens then. It is a draft for review, and nothing here is
built. In the definitions, `+` marks what is new, and `-` what goes.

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
2. **The default is the host's own.** A plugin describes what the host does with an order that leaves the parameter out.
   Where the host refuses such an order, the parameter is required.
3. **The order that comes back has the value that was used.** A default is never hidden.
4. **A parameter that is added later is never required in a market that took orders without it.** Its default is what
   happened before.
5. **No is always an answer.** `false` is accepted for reduce only and post only, and `none` for leverage, also where
   the parameter is not applicable. So one program can state everything in every market.

Hosts differ in their defaults. A program for more than one host states each parameter that matters to it.

## The parameters

Side, size, price, and the price and condition of a trigger have no default anywhere, and are always required.

| Parameter | Contracts | Spot |
|---|---|---|
| `reduce_only` | default `false` | not applicable, but default `false` on Kraken margin |
| `post_only` | default `false` | default `false` |
| `time_in_force` of a limit order | default or required, by host | default or required, by host |
| `time_in_force` of a market order | default or required, by host | default or required, by host |
| `reference` of a trigger | default or required, by host | by host. Not applicable where the host fixes it |
| `leverage` | not applicable | default `none` where the market offers leverage |
| `position_effect` | see below | not applicable |

What the hosts say of a limit order that has no time in force:

| Host | Then | So it is |
|---|---|---|
| [Bybit](https://bybit-exchange.github.io/docs/v5/order/create-order) | good till cancelled | a default |
| [Kraken](https://docs.kraken.com/api-reference/trading/add-order) | good till cancelled | a default |
| [Binance spot](https://github.com/binance/binance-spot-api-docs/blob/master/rest-api.md) | refused | required |

**Position effect** depends on the account, and not only on the market. In hedging mode an order must say whether it
opens or closes, and in netting mode it need not. A market's description cannot say which mode an account is in. So this is a
rule of the parameter itself, and it has no default.

## In the API

```diff
+// A parameter that is yes or no. Where a market does not have it, only false is accepted.
+message FlagSpec {
+  // What an order that leaves it out takes; absent when an order must state it.
+  optional bool default = 1;
+}

+message LimitOrderTifSpec {
+  repeated LimitOrderTif supported = 1;
+  // One of the supported; absent when an order must state it.
+  optional LimitOrderTif default = 2;
+}

+message MarketOrderTifSpec {
+  repeated MarketOrderTif supported = 1;
+  optional MarketOrderTif default = 2;
+}

 message LimitOrderOptionSupport {
-  bool supports_reduce_only = 1;
-  repeated LimitOrderTif supported_time_in_force = 2;
-  bool supports_post_only = 3;
+  // Absent when it is not applicable. So are the others.
+  optional FlagSpec reduce_only = 5;
+  LimitOrderTifSpec time_in_force = 6;
+  optional FlagSpec post_only = 7;
   bool supports_position_effect = 4;
 }

 message MarketOrderOptionSupport {
-  bool supports_reduce_only = 1;
-  repeated MarketOrderTif supported_time_in_force = 2;
+  optional FlagSpec reduce_only = 4;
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

In `NewOrder`, the rule `required` goes from `reduce_only`, `post_only` and both kinds of `time_in_force`. An order that
is sent today stays valid.

Leverage is described in [margin-api.md](margin-api.md), and its default is in the market's `OrderChoice`.

## In the SDK

`Market.requireAccepts(order)` checks an order against its market before it is sent. It takes on the defaults too: it
returns the order with each one put in, or refuses it. So no plugin works out a default for itself.

In the conformance suite, a check submits an order without the parameter and one with the default stated, and compares
what the host made of them.

## Not checked yet

- What Binance futures, VALR, Hyperliquid, OKX, Coinbase and Alpaca do with each parameter that is left out.
- Whether a host refuses a `false` that is sent where the parameter is not applicable. A plugin then leaves it out.
