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
+  // The collateral set aside for this side; absent in cross, and when the host does not report it.
+  optional plurex.common.v1.AssetValue isolated_collateral = 7;
 }

 message MarketPosition {
   ...
+  // Absent when nothing stands behind the position but the price paid for it, as for a share bought without margin.
+  optional MarginMode margin_mode = 5;
 }

+// An asset the account borrowed and owes back. What is owed inside a position is not listed here.
+message Loan {
+  // Identifies the loan within the account, and is the same each time it is read. Treat it as opaque.
+  string id = 1;
+  string asset = 2;
+  // What is owed, without the interest in accrued_interest. Always above zero.
+  string amount = 3;
+  // Interest that is owed and not yet in the amount; absent when the host does not report it.
+  optional string accrued_interest = 4;
+  // A fraction for a year, so 0.0675 is 6.75%; absent when the host does not report it.
+  optional string annual_interest_rate = 5;
+  // The group of the wallets the loan belongs with; absent when the host does not divide an account's wallets.
+  optional string group = 6;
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
+  // Whether GetMarketMarginMode is supported on this market.
+  bool supports_get = 2;
+  // What a call to SetMarketMarginMode affects; if absent, the mode cannot be set on this market.
+  optional MarketSettingEffectScope set_effect_scope = 3;
+}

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

## Orders on margin in a spot market

```diff
 message Market {
   ...
+  // Absent when nobody can trade on margin here, and on a market that is not spot.
+  optional SpotMarginSpec spot_margin = 9;
 }

+message SpotMarginSpec {
+  // Whether each order says if it is on margin. If false, the account's own settings decide.
+  bool set_on_order = 1;
+  // Absent when an order on this side cannot be on margin.
+  optional Side buy = 2;
+  optional Side sell = 3;
+
+  message Side {
+    // The leverage an order on margin must state; absent when an order does not take one.
+    optional OrderLeverageSpec order_leverage = 1;
+  }
+}

 message NewOrder {
   ...
+  // Whether the order may use borrowed money. Required where the market's spot_margin.set_on_order is true, and
+  // refused elsewhere.
+  optional bool on_margin = 10;
+  // Required when on_margin is true and the market's spot_margin has an order_leverage for this side, and refused
+  // otherwise.
+  optional string leverage = 11;
 }

 message Order {
   ...
+  // Absent when the host does not report it.
+  optional bool on_margin = 19;
+  optional string leverage = 20;
 }
```

| Host | `set_on_order` | `order_leverage` |
|---|---|---|
| Kraken | true | yes, and it can differ for buy and sell |
| Bybit, VALR | true | no |
| Alpaca | false | no |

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
- An order on a spot market that offers margin must say `on_margin`.
- A market with a margin mode setting can hold isolated positions, where a program saw only cross.
