# Margin, collateral and leverage

This is the domain behind the API: what the things are, and how they relate, on every exchange. It is not the API. A
name here can differ from a message in the API, and the last section says where they differ today. It is a draft.

## The model

```mermaid
classDiagram
  direction TB

  class Account
  class Wallet {
    amount
    reserved
    available = amount - reserved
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
  Loan "*" --> "1" Asset : is owed in
  Wallet "1" <-- "*" Collateral : comes from
  MarginPool "1" *-- "*" Collateral : is made of
  MarginPool "*" --> "1" Asset : is valued in
  MarginPool "1" o-- "*" Exposure : backs
  MarginPool "1" o-- "*" OpenOrder : sets margin aside for
  Exposure <|-- Position
  Exposure <|-- Loan
  Position "*" --> "1" Market : is in
  Leverage "0..1" --> "*" Exposure : sets the initial margin of
  Market "1" *-- "*" RiskTier : has
  RiskTier "1" --> "*" Position : sets the maintenance margin of
```

- **Wallet**: an asset that an account physically holds. Part of it can be reserved, for an open order or a transfer out.
  It is never below zero. It belongs to an asset and not to a market, so it does not matter what the asset was bought
  with. A share that an account owns is in a wallet.
- **Margin pool**: the collateral that stands behind a set of exposures, valued in one asset. The host compares the
  pool's equity with what its exposures need.
- **Collateral**: what a wallet puts into a pool. Its weight is how much of its price the host counts. The weight
  belongs here and not to the asset, because two hosts, or two pools, can weigh one asset differently.
- **Equity**: the value of the pool's collateral, plus the unrealized profit and loss of its positions, less its loans.
- **Exposure**: what can lose money beyond what was paid for it, and so needs margin. There are two kinds:
  - a **position**: what was bought or sold in one market, and gains or loses with its price. In a contract nothing is
    borrowed. In a spot market a position is the record of a trade whose assets are in the wallets and loans;
  - a **loan**: an asset that was borrowed, and is owed back with interest. A spot order on margin always makes one.
- **Initial margin**: what the pool must have free before an exposure is opened.
- **Maintenance margin**: what the pool must keep. When its equity falls below this, the host can start closing
  positions. Some hosts also warn before that point.
- **Leverage**: a choice that sets the initial margin: `initial margin = notional / leverage`. It does not change the
  size of a position, its profit, or its maintenance margin.
- **Risk tier**: the host's own rule. A larger position has a higher maintenance rate and a lower maximum leverage.

## The portfolio and the market state

There are two views of an account, and each answers one question.

| View | Question | Has |
|---|---|---|
| Portfolio | What does the account have, and what does it owe? | Wallets, positions and loans |
| Market state | What can it trade with, in this market? | What is available there, and what is open there |

```mermaid
classDiagram
  direction LR

  class Portfolio
  class Wallet {
    asset
    amount
    available
  }
  class Loan {
    asset
    amount
    interest
    rate
  }
  class Position {
    market
    side
    size
    averageEntryPrice
    unrealizedPnl
  }
  class AssetHolding {
    <<worked out>>
    asset
    held = sum of wallets
    owed = sum of loans
    net = held - owed
  }

  Portfolio "1" *-- "*" Wallet
  Portfolio "1" *-- "*" Loan
  Portfolio "1" *-- "*" Position
  AssetHolding "1" ..> "*" Wallet : adds up
  AssetHolding "1" ..> "*" Loan : takes away
  AssetHolding "1" ..> "*" Position : shows, in spot
```

- The portfolio is three plain lists: wallets, loans and positions. None is inside another.
- A position is long or short in one market. A contract position moves no asset. A spot position does, and what it moved
  is already in the wallets and loans. So positions are never added to them.
- An asset holding is a summary of one asset. It is worked out from the three lists, and no host is asked for it, so it
  cannot disagree with them.

An example, where a broker keeps two listings of one share apart:

| List | TSLA |
|---|---|
| Wallets | 10 |
| Loans | 4 |
| Positions | long 10 in TSLA/USD at 250 USD, and short 4 in TSLA/GBP at 200 GBP |
| Asset holding | held 10, owed 4, net 6 |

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

The state says what an account can trade with in one market. What it owes is in the portfolio. A spot market is always
spot. Margin is one thing beside its balances, and is absent where the account cannot trade on margin.

```mermaid
classDiagram
  direction LR

  class MarketState {
    <<abstract>>
    market
  }
  class Spot
  class Derivative {
    marginMode
  }
  class AssetBalance {
    available
  }
  class SpotMargin
  class MarketCollateral {
    total
    available
  }
  class Leverage {
    multiple
  }
  class MarketPosition {
    longSide 0..1
    shortSide 0..1
  }

  MarketState <|-- Spot
  MarketState <|-- Derivative
  Spot "1" *-- "2" AssetBalance : base and quote
  Spot "1" *-- "0..1" MarketPosition : position
  Spot "1" *-- "0..1" SpotMargin : margin
  SpotMargin "1" *-- "1" MarketCollateral
  SpotMargin "1" *-- "0..1" Leverage
  Derivative "1" *-- "1" MarketCollateral
  Derivative "1" *-- "0..1" Leverage
  Derivative "1" *-- "1" MarketPosition
```

| Spot state | Means | Seen on |
|---|---|---|
| No margin, no position | Bought with the account's own money, and no entry price is reported | plain spot |
| No margin, a position | Bought with the account's own money, and the host reports the entry price | Alpaca, without margin |
| Margin, no position | An order can borrow, and no entry price is reported | Bybit, VALR, Binance margin |
| Margin and a position | An order can borrow, and the host reports the entry price | Kraken, Alpaca |

- What is available is the account's own. What it could borrow is not in it: that follows from the collateral.
- The position is what is open in this market, and so what an order can close. It is never added to a balance.
- A position with no side means that none is open. The position is absent only where the host does not report them, so a
  program knows before its first order which it is.
- A derivative is always on margin, so its collateral and position are directly in its state, with the margin mode they
  are in: cross or isolated.

## Where cross or isolated is chosen

| Chosen on | Seen on |
|---|---|
| The market | contracts on Binance and Hyperliquid |
| The whole account | Bybit |
| Nowhere: always cross | VALR, Alpaca |
| Each order | OKX. Not covered, see below |

- It is a setting, read and changed as position mode is. A market says which modes it takes, and how far a change reaches.
- An account has one mode in a market at a time. So a market's state has one collateral, one leverage and one position.
- A host where each order chooses is used in cross only. A position there in the other mode, opened by another program,
  is listed with its own mode. The market's state is refused while there is one, because it cannot be told truthfully.
- Spot margin is cross only.

## Where leverage is chosen

| Chosen on | Seen on |
|---|---|
| Each order | Kraken spot margin |
| The market | contracts on Binance, Bybit and Hyperliquid |
| The market, for cross and isolated apart | OKX, where only cross is covered |
| The whole account, as the most it can use | Alpaca |
| Nowhere | portfolio margin, and spot on VALR |

- The state of a market shows leverage only where it is a setting. Where it is absent, there is no such setting.
- An order states its leverage only where the host takes it on each order, and then it must.
- A market's description says which of these applies, and the range.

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
| Alpaca, US shares | one | USD | none |

## What is not settled

1. **When are two listings of one share one asset?** Where a broker keeps them apart, they cannot be one wallet.
2. **Can one exposure count in two pools?** Binance counts an isolated position in the totals of its asset as well.
3. **Is a warning level part of the model?** An exchange can send a warning, but the level is not always given.

## Where the API differs today

| Here | In the API |
|---|---|
| Margin pool | `MarginState`, called a margin group. It has totals, and does not say what is in it |
| Cross and isolated | Not there. Nothing says which pool a position is in |
| Loan | Not there |
| Collateral and its weight | Not there. Only the pool's total value is given |
| Leverage | `MarketLeverageSetting`: one for each market |
| Risk tier | Not there. `MarketLeverageSpec.max` gives only the highest leverage |
