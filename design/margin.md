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
  - a **position**: a contract that gains or loses with a price. Nothing is borrowed;
  - a **loan**: an asset that was borrowed, and is owed back with interest. A spot order on margin makes one.
    Spot on margin is a loan and never a position.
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
2. **How does Kraken fit?** It reports spot bought on margin as a position, with the asset bought kept apart from the
   account's balances. In this model that is a loan, and a wallet that holds what was bought with it.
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
