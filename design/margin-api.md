# The margin model in the API

What [the model](margin.md) changes in `plurex.execution.hosts.v1`, and why. The contract on this branch has these
changes in full, with its rules of validation. The gateway, the plugins and the clients do not follow it yet. Here `+`
marks what is new, and `-` what goes.

## Portfolio

Wallets do not change. What they hold is widened in the comment: a wallet holds an asset that is not in a position.

```diff
+enum MarginMode {
+  MARGIN_MODE_UNSPECIFIED = 0;
+  // The position shares its collateral with others, and a loss in one can bring down the rest.
+  MARGIN_MODE_CROSS = 1;
+  // The position can lose only the collateral set aside for it.
+  MARGIN_MODE_ISOLATED = 2;
+}

 message Position {
   ...
+  // What the host needs behind this side. Each is absent when the host does not report it for a position.
+  optional plurex.common.v1.AssetValue initial_margin = 7;
+  optional plurex.common.v1.AssetValue maintenance_margin = 8;
+  // The collateral set aside for this side; absent in cross, and when the host does not report it.
+  optional plurex.common.v1.AssetValue isolated_collateral = 9;
 }

 message MarketPosition {
   ...
+  // Absent when nothing stands behind the position but the price paid for it, as for a share bought without margin.
+  optional MarginMode margin_mode = 5;
 }

+// What the account owes of one asset. There is one for each asset. What is owed inside a position is not here.
+message Loan {
+  string asset = 1;
+  // Always above zero. It has the interest in it where the host counts the interest as owed.
+  string amount = 2;
+}

 service AccountService {
+  rpc ListLoans(ListLoansRequest) returns (ListLoansResponse);
 }
```

### Repaying a loan

An order can borrow, and on some hosts the order that closes the trade does not pay the loan back. So there is a call
for it:

```diff
+message RepayLoanRequest {
+  string asset = 1;
+  // If absent, as much as the account can repay from what it holds of the asset.
+  optional string amount = 2;
+}

 service AccountService {
+  rpc RepayLoan(RepayLoanRequest) returns (RepayLoanResponse);
 }
```

It uses only what the account holds of the asset, and sells nothing else to pay for it. On Bybit it is the repayment
without conversion. Whether VALR repays by itself is still to be checked.

## Market state

```diff
 message MarketState {
   oneof state {
     Derivative derivative = 2;
     Spot spot = 3;
-    SpotMargin spot_margin = 4;
+    // 4 is reserved.
   }

   message Derivative {
     optional MarketLeverageSetting leverage_setting = 1;
     MarketCollateral collateral = 2;
     MarketPosition position = 3;
   }

   message Spot {
     AssetBalance base = 1;
     AssetBalance quote = 2;
+    // What is open here. With no side, nothing is. Absent when the host does not report positions in spot markets.
+    optional MarketPosition position = 3;
+    // Absent when the account cannot trade on margin here.
+    optional SpotMargin margin = 4;
   }

   message SpotMargin {
-    MarketLeverageSetting leverage_setting = 1;
+    // Absent when the leverage is not a setting here.
+    optional MarketLeverageSetting leverage_setting = 1;
     MarketCollateral collateral = 2;
-    AssetBalance base = 3;
-    AssetBalance quote = 4;
   }
 }
```

The margin mode of a derivative market is in its `position`, which is there even when no side is open. So it is said
once. In a derivative market it is never absent.

## One shape for leverage, margin mode and position mode

A market describes the three in the same way, each with a `Spec` of its own:

| Part | Says | Leverage | Margin mode | Position mode |
|---|---|---|---|---|
| base: `Fixed` | the host fixes it, at this value | yes | yes | yes |
| base: `Setting` | the account has a setting: the supported values, its scope, and whether it can be read and set | yes | yes | yes |
| `order_choice` | what an order can say for itself alone | yes | not now | no |

All three are directly in `Market`, and `MarketSettingSpecs` goes, because not all of them are settings in every
market.

```diff
-message MarketSettingSpecs { ... }

 message Market {
   ...
-  MarketSettingSpecs setting_specs = 5;
+  // Absent where the market has no leverage. In a spot market, it is what says that leverage is offered.
+  optional MarketLeverageSpec leverage = 9;
+  // Absent where the market has no leverage.
+  optional MarketMarginModeSpec margin_mode = 10;
+  // Absent where the host does not report positions.
+  optional MarketPositionModeSpec position_mode = 11;
 }
```

## Margin mode

```diff
+message MarketMarginModeSpec {
+  oneof base {
+    Fixed fixed = 1;
+    Setting setting = 2;
+  }
+
+  // The host fixes it.
+  message Fixed {
+    MarginMode mode = 1;
+  }
+
+  // The account has a setting.
+  message Setting {
+    repeated MarginMode supported_modes = 1;
+    // What shares the setting: this market, a group of markets, or the whole account.
+    MarketSettingEffectScope scope = 2;
+    bool supports_get = 3;
+    bool supports_set = 4;
+  }
+}

 service AccountService {
+  rpc GetMarketMarginMode(GetMarketMarginModeRequest) returns (GetMarketMarginModeResponse);
+  rpc SetMarketMarginMode(SetMarketMarginModeRequest) returns (SetMarketMarginModeResponse);
 }
```

| Market | Base |
|---|---|
| Contracts on Binance | `Setting` of the market: cross, isolated |
| Contracts on Bybit | `Setting` of the account: cross, isolated |
| Contracts on Hyperliquid | `Setting` of the market, or `Fixed`: isolated, where a market takes no other |
| Contracts on VALR, and every spot market with leverage | `Fixed`: cross |

- On OKX each order chooses the mode. An `order_choice` can be added later and breaks nothing. What is missing for it
  is not the field: it is that a market could then have two positions at once, one in each mode.
- On some hosts one call sets leverage and margin mode together. A change of one through this API never changes the
  other. The plugin reads the one that stays, and sends it along.

## Position mode

```diff
 message MarketPositionModeSpec {
-  repeated PositionMode supported_modes = 1;
-  bool supports_get = 2;
-  optional MarketSettingEffectScope set_effect_scope = 3;
+  oneof base {
+    Fixed fixed = 4;
+    Setting setting = 5;
+  }
+
+  message Fixed {
+    PositionMode mode = 1;
+  }
+
+  message Setting {
+    repeated PositionMode supported_modes = 1;
+    MarketSettingEffectScope scope = 2;
+    bool supports_get = 3;
+    bool supports_set = 4;
+  }
 }
```

## Leverage

```diff
 message MarketLeverageSpec {
-  string min = 1;
-  string max = 2;
-  string step = 3;
-  bool supports_get = 4;
-  optional MarketSettingEffectScope set_effect_scope = 5;
+  // The leverage that applies in this market without an order saying its own. Absent where there is none, and only an
+  // order can give it.
+  oneof base {
+    Fixed fixed = 6;
+    Setting setting = 7;
+  }
+  // What an order can say. Absent where an order cannot say anything, and then the base always applies.
+  optional OrderChoice order_choice = 8;
+  // The sides that can use leverage. A market can offer it to buy and not to sell.
+  repeated plurex.common.v1.OrderSide supported_sides = 9;
+
+  // The host fixes it.
+  message Fixed {
+    string ratio = 1;
+  }
+
+  // The account has a setting.
+  message Setting {
+    LeverageValues supported_ratios = 1;
+    // What shares the setting: this market, a group of markets, or the whole account.
+    MarketSettingEffectScope scope = 2;
+    bool supports_get = 3;
+    bool supports_set = 4;
+    bool supports_leverage_by_side = 5;
+  }
+
+  // The choices an order has.
+  message OrderChoice {
+    // The order can use no leverage, and so borrow nothing.
+    bool supports_none = 1;
+    // The order can give its own ratio, for itself alone. Absent where it cannot.
+    optional LeverageValues supported_ratios = 2;
+    // What an order that leaves it out takes; absent when an order must state it.
+    optional OrderLeverage default = 3;
+  }
 }

+// The ratios that are accepted.
+message LeverageValues {
+  oneof values {
+    Range range = 1;
+    ExplicitSet explicit_set = 2;
+  }
+
+  // From min to max, both included, where a valid value is min plus a whole number of steps.
+  message Range {
+    string min = 1;
+    string max = 2;
+    string step = 3;
+  }
+
+  // Only these, from the lowest to the highest. There is at least one, and none is there twice.
+  message ExplicitSet {
+    repeated string ratios = 1;
+  }
+}
```

A plugin gives the form that its host publishes: a range where the host gives limits, a set where it gives a list. In
Kotlin, `LeverageValues` is a sealed interface with `Range` and `ExplicitSet`.

`MarketLeverageSetting` is the setting now. A market's state has it only where the base is `Setting`. It has one number for
each side, and so has the call that sets it:

```diff
 message MarketLeverageSetting {
   message Enabled {
-    string leverage = 1;
+    string long_leverage = 2;
+    string short_leverage = 3;
   }
 }

 message SetMarketLeverageRequest {
-  string leverage = 2;
+  string long_leverage = 3;
+  string short_leverage = 4;
 }
```

The two are the same almost everywhere. They can differ where the market's `supports_leverage_by_side` is true, and
then only in hedging mode with isolated margin, as on Bybit and OKX. The margin of each side follows from its own
leverage.

## Leverage on an order

```diff
+// Whether an order uses leverage, and which.
+message OrderLeverage {
+  oneof choice {
+    NoLeverage none = 1;
+    Market market = 2;
+    // This ratio, for this order alone. Only where order_choice has supported ratios. It changes no setting.
+    string ratio = 3;
+  }
+
+  // The order uses only what the account has, and borrows nothing. Only where order_choice supports it.
+  message NoLeverage {}
+
+  // The order uses the market's base: the setting, or the fixed one. Only where the market has a base.
+  message Market {}
+}

 message NewOrder {
   ...
+  // If it is absent, the order takes the default of the market's order_choice.
+  optional OrderLeverage leverage = 10;
 }

 message Order {
   ...
+  // As it was submitted; absent when the host does not report it.
+  optional OrderLeverage leverage = 19;
 }
```

| Market | Base | Order choice | An order can say |
|---|---|---|---|
| Contracts we have today | `Setting`: a `Range` | absent | nothing |
| Alpaca | `Setting` of the account: 1, 2, 4 | absent | nothing |
| Bybit spot | `Setting` of the account: a `Range` | none | `none`, `market` |
| VALR spot | `Fixed`: 10 | none | `none`, `market` |
| Kraken spot | absent | none, or a ratio from a set such as 2, 3, 4, 5 | `none`, `ratio` |
| A setting that an order can override | `Setting` | a ratio | `market`, `ratio` |

Where a spot market offers leverage, the default is `none`: an order that says nothing borrows nothing. See
[order-parameters.md](order-parameters.md).

No provider that is planned needs the last row. It is there to show that the shape has room for it.

## Margin pools

`MarginState` has the totals of a "margin group", and nothing says what is in the group. It becomes `MarginPool`, the
word of the model, so that it is not taken for a wallet's group. A pool is always cross: an isolated position has its
own numbers, and is in no pool. So each position is behind one thing, and no margin is counted twice.

```diff
-message MarginState {
-  string margin_group_id = 1;
+// Collateral that the account's cross positions and loans share, and the margin they need, valued in value_asset.
+message MarginPool {
+  // Identifies the pool within the account, and is the same each time it is read. Treat it as opaque.
+  string id = 1;
   string value_asset = 2;
   string collateral_value = 3;
   string initial_margin = 4;
   optional string maintenance_margin = 5;
   optional string maintenance_margin_usage = 6;
 }

 message MarketPosition {
   ...
+  // The pool behind the position. Absent when it is isolated, or has no margin.
+  optional string margin_pool_id = 6;
 }

 message MarketCollateral {
   ...
+  // The pool that a new order here draws on. Absent in isolated.
+  optional string margin_pool_id = 4;
 }

 service AccountService {
-  rpc ListMarginStates(ListMarginStatesRequest) returns (ListMarginStatesResponse);
+  rpc ListMarginPools(ListMarginPoolsRequest) returns (ListMarginPoolsResponse);
 }
```

- To see what shares a pool, take the positions that have its ID.
- A host can count isolated positions in its totals, as Binance does for each margin asset. The plugin takes them out.
- The weight of each asset, and which wallets and loans a pool counts, are not in the API yet.

## Capabilities

```diff
 message HostCapabilities {
+  bool supports_get_market_margin_mode = 19;
+  bool supports_set_market_margin_mode = 20;
+  bool supports_list_loans = 21;
+  bool supports_repay_loan = 22;
 }
```

## What it asks of the providers we have

| Provider | To do |
|---|---|
| Binance | List an isolated position as isolated. Read and set the margin mode, for each market |
| Bybit | List what is borrowed as loans. Today it is in a wallet's total, and nothing says it is owed. Accept an account in isolated margin. Margin mode for the account. Orders on margin in spot |
| VALR | List what is borrowed as loans. Orders on margin in spot |

Asset exposure is worked out in the clients from the three lists, and is not a call. It can follow later.

## What breaks a program

- `MarketState.SpotMargin` is no longer a state of its own. No provider sends it today.
- `MarginState` is `MarginPool`, and has cross positions only.
- The leverage setting has a number for each side.
- `MarketSettingSpecs` goes. Leverage and position mode are directly in `Market`, in a new shape.
- A market with a margin mode setting can hold isolated positions, where a program saw only cross.
