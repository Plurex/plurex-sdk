# The margin model in the API

What [the model](margin.md) changes in `plurex.execution.hosts.v1`. It is a draft for review, and nothing here is built.
Rules of validation and most comments are left out. `+` marks what is new, and `-` what goes.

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

## Margin mode as a setting

It works as position mode does.

```diff
+message MarketMarginModeSpec {
+  repeated MarginMode supported_modes = 1;
+  // What shares the setting: this market, a group of markets, or the whole account.
+  MarketSettingEffectScope scope = 2;
+  bool supports_get = 3;
+  bool supports_set = 4;
+}

 message MarketPositionModeSpec {
   repeated PositionMode supported_modes = 1;
   bool supports_get = 2;
-  optional MarketSettingEffectScope set_effect_scope = 3;
+  MarketSettingEffectScope scope = 4;
+  bool supports_set = 5;
 }

 message MarketSettingSpecs {
   optional MarketLeverageSpec leverage = 1;
   optional MarketPositionModeSpec position_mode = 2;
+  optional MarketMarginModeSpec margin_mode = 3;
 }

 service AccountService {
+  rpc GetMarketMarginMode(GetMarketMarginModeRequest) returns (GetMarketMarginModeResponse);
+  rpc SetMarketMarginMode(SetMarketMarginModeRequest) returns (SetMarketMarginModeResponse);
 }
```

## Leverage: what is possible, and what is set

`MarketLeverageSpec` moves from the market's settings to the market, because leverage is not always a setting. It is
absent where a market has no leverage. On a spot market, it is what says that margin is offered.

```diff
 message MarketSettingSpecs {
-  optional MarketLeverageSpec leverage = 1;
 }

 message Market {
   ...
+  optional MarketLeverageSpec leverage = 9;
 }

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
+    LeverageValues values = 1;
+    // What shares the setting: this market, a group of markets, or the whole account.
+    MarketSettingEffectScope scope = 2;
+    bool supports_get = 3;
+    bool supports_set = 4;
+  }
+
+  // The choices an order has.
+  message OrderChoice {
+    // The order can use no leverage, and so borrow nothing.
+    bool supports_none = 1;
+    // The order can give its own ratio, for itself alone. Absent where it cannot.
+    optional LeverageValues ratio = 2;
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

`MarketLeverageSetting` stays as it is: the setting now. A market's state has it only where the base is `Setting`.

## Leverage on an order

```diff
+// Whether an order uses leverage, and which.
+message OrderLeverage {
+  oneof choice {
+    None none = 1;
+    Market market = 2;
+    // This ratio, for this order alone. Only where the market's order_choice has a ratio. It changes no setting.
+    string ratio = 3;
+  }
+
+  // The order uses only what the account has, and borrows nothing. Only where order_choice supports it.
+  message None {}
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

## Capabilities

```diff
 message HostCapabilities {
+  bool supports_list_loans = 19;
+  bool supports_get_market_margin_mode = 20;
+  bool supports_set_market_margin_mode = 21;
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
- `MarketLeverageSpec` is in a new place, and its range, `supports_get` and `set_effect_scope` are
  inside its `Setting`.
- A market with a margin mode setting can hold isolated positions, where a program saw only cross.
