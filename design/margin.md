# Margin, collateral and leverage

This is the domain behind the API: what the things are, and how they relate, on every exchange. It is not the API. A
name here can differ from a message in the API, and the last section says where they differ today. It is a draft.

## The model

```mermaid
classDiagram
  direction TB

  class Account
  class Wallet {
    total
    reserved
    available = total - reserved
  }
  class Asset
  class Collateral {
    amount
    weight
    value = amount x price x weight
  }
  class MarginPool {
    equity
    initialMargin
    maintenanceMargin
    free = equity - initialMargin
  }
  class Exposure {
    <<abstract>>
    notional
    initialMargin
    maintenanceMargin
  }
  class Position {
    side
    size
    entryPrice
    unrealizedPnl
  }
  class Loan {
    amount
    interestRate
  }
  class OpenOrder
  class Leverage {
    multiple
  }
  class RiskTier {
    upToNotional
    maxLeverage
    maintenanceRate
  }
  class Market

  Account "1" *-- "*" Wallet : has
  Account "1" *-- "*" MarginPool : has
  Wallet "*" --> "1" Asset : holds
  Wallet "1" <-- "*" Collateral : comes from
  MarginPool "1" *-- "*" Collateral : is made of
  MarginPool "*" --> "1" Asset : is valued in
  MarginPool "1" o-- "*" Exposure : backs
  MarginPool "1" o-- "*" OpenOrder : sets margin aside for
  Exposure <|-- Position
  Exposure <|-- Loan
  Loan "*" --> "1" Asset : is owed in
  Position "*" --> "1" Market : is in
  Leverage "0..1" --> "*" Exposure : sets the initial margin of
  Market "1" *-- "*" RiskTier : has
  RiskTier "1" --> "*" Position : sets the maintenance margin of
```

- **Wallet**: one asset that an account holds. Part of it can be reserved, for an open order or a transfer out.
- **Margin pool**: the collateral that stands behind a set of exposures, valued in one asset. The host compares the
  pool's equity with what its exposures need.
- **Collateral**: what a wallet puts into a pool. Its weight is how much of its price the host counts. The weight
  belongs here and not to the asset, because two hosts, or two pools, can weigh one asset differently.
- **Equity**: the value of the pool's collateral, plus the unrealized profit and loss of its positions, less its loans.
- **Exposure**: what can lose money beyond what was paid for it, and so needs margin. There are two kinds:
  - a **position**: a holding in one market that gains or loses with its price. In a contract nothing is borrowed. In
    a spot market it is an asset bought or sold with borrowed money and kept apart from the wallets, with its own loan;
  - a **loan**: an asset that was borrowed, and is owed back with interest. A spot order on margin always makes one.
- **Initial margin**: what the pool must have free before an exposure is opened.
- **Maintenance margin**: what the pool must keep. When its equity falls below this, the host can start closing
  positions. Some hosts also warn before that point.
- **Leverage**: a choice that sets the initial margin: `initial margin = notional / leverage`. It does not change the
  size of a position, its profit, or its maintenance margin.
- **Risk tier**: the host's own rule. A larger position has a higher maintenance rate and a lower maximum leverage.

## Cross and isolated

The two are not two kinds of position. They are two answers to one question: which pool is behind it?

```mermaid
classDiagram
  direction LR

  class MarginPool {
    <<abstract>>
  }
  class CrossPool {
    draws on whole wallets
  }
  class IsolatedPool {
    holds an amount set aside
  }
  class Wallet
  class Exposure

  MarginPool <|-- CrossPool
  MarginPool <|-- IsolatedPool
  CrossPool "*" --> "1..*" Wallet : can use all of
  IsolatedPool "*" --> "1" Wallet : was given an amount from
  CrossPool "1" o-- "*" Exposure : backs many
  IsolatedPool "1" o-- "1" Exposure : backs one
```

In a cross pool, a loss in one position is paid from everything in the pool, and can bring down the others. In an
isolated pool, a position can lose only what was set aside for it.

## An account's state in one market

The state answers three questions: what can a new order use, what is held, and what is owed. There are four forms. A
market has one form for an account, and two accounts can have different forms in one market.

```mermaid
classDiagram
  direction TB

  class MarketState {
    <<abstract>>
    market
  }
  class Spot
  class SpotMargin
  class SpotPosition
  class Derivative
  class AssetBalance {
    available
  }
  class Loan {
    owed
    interest
  }
  class MarketCollateral {
    total
    available
  }
  class Position {
    side
    size
    entryPrice
    unrealizedPnl
  }

  MarketState <|-- Spot
  MarketState <|-- SpotMargin
  MarketState <|-- SpotPosition
  MarketState <|-- Derivative

  Spot "1" *-- "2" AssetBalance : base and quote
  SpotMargin "1" *-- "2" AssetBalance : base and quote
  SpotMargin "1" *-- "0..2" Loan : in base and quote
  SpotMargin "1" *-- "1" MarketCollateral
  SpotPosition "1" *-- "2" AssetBalance : base and quote
  SpotPosition "1" *-- "1" MarketCollateral
  SpotPosition "1" *-- "0..1" Position
  Derivative "1" *-- "1" MarketCollateral
  Derivative "1" *-- "0..*" Position
  Position "1" *-- "0..1" Loan : in a spot market
```

| Form | A new order uses | What is bought goes to | Ends by | Seen on |
|---|---|---|---|---|
| Spot | your own balance | a wallet | selling it | every spot market |
| Spot margin | your balance and a loan against collateral | a wallet | paying back the loan | Bybit, VALR, Binance margin |
| Spot position | your balance, or a loan against collateral | the position | closing or settling it | Kraken, some OKX accounts |
| Derivative | collateral | the position | closing it | every contract market |

- A balance is what the account owns. What it could borrow is not in it: that follows from the collateral.
- Reduce only has a meaning only where there is a position: in the last two forms.
- A loan in base or quote is shown in every market of that asset, because it belongs to the account. Loans cannot be
  added up across markets.

## The same model on each exchange

An exchange differs in how many pools an account has, and in what each one draws on.

| Account | Cross pools | Valued in | Isolated pools |
|---|---|---|---|
| Binance USDⓈ-M, single-asset margin | one for each margin asset | that asset | one for each isolated position |
| Binance USDⓈ-M, multi-assets margin | one | USD | none |
| Binance COIN-M | one for each margin asset | that asset | one for each isolated position |
| Bybit unified, cross or portfolio margin | one | USD | none |
| Bybit unified, isolated margin | none | | one for each position |
| VALR | one | the account's reference currency | none |
| OKX, futures mode | one for each settlement currency | that currency | one for each isolated position |
| OKX, multi-currency or portfolio margin | one | USD | one for each isolated position |
| Hyperliquid, standard | one for each set of perpetual markets | its collateral asset | one for each isolated position |
| Hyperliquid, unified | one for each collateral asset | that asset | one for each isolated position |
| Kraken spot margin | one | an asset you ask for | none |

## What is not settled

1. **Is a loan a thing of its own, or a wallet with a balance below zero?**
2. **Are the four forms of a market's state the right ones?** The API has three today. Its spot margin form needs a
   leverage setting, and has no loan.
3. **Where does leverage belong?** It can be given on an order (Kraken), on a market (Binance), on a market for each
   margin mode and side (OKX), or nowhere (portfolio margin).
4. **Who chooses the pool?** An order (OKX), a market's setting (Binance, Hyperliquid) or the account (Bybit).
5. **Can one exposure count in two pools?** Binance counts an isolated position in the totals of its asset as well.
6. **Is a warning level part of the model?** An exchange can send a warning, but the level is not always given.

## Where the API differs today

| Here | In the API |
|---|---|
| Margin pool | `MarginState`, called a margin group. It has totals, and does not say what is in it |
| Cross and isolated | Not there. Nothing says which pool a position is in |
| Loan | Not there |
| Collateral and its weight | Not there. Only the pool's total value is given |
| Leverage | `MarketLeverageSetting`: one for each market |
| Risk tier | Not there. `MarketLeverageSpec.max` gives only the highest leverage |
