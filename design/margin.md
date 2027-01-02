# Margin, collateral and leverage

This is the domain behind the API: what the things are, and how they relate, on every exchange. It is not the API.
It is a draft.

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
  class MarginUser {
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
  MarginPool "1" o-- "*" MarginUser : backs
  MarginPool "1" o-- "*" OpenOrder : sets margin aside for
  MarginUser <|-- Position
  MarginUser <|-- Loan
  Position "*" --> "1" Market : is in
  Leverage "0..1" --> "*" MarginUser : sets the initial margin of
  Market "1" *-- "*" RiskTier : has
  RiskTier "1" --> "*" Position : sets the maintenance margin of
```

- **Wallet**: an asset that an account holds and that is not in a position, such as cash or coins. Part of it can be
  reserved, for an open order or a transfer out. It is never below zero. It belongs to an asset and not to a market.
- **Margin pool**: the collateral that stands behind a set of positions and loans, valued in one asset. The host
  compares the pool's equity with what they need.
- **Collateral**: what a wallet puts into a pool. Its weight is how much of its price the host counts. The weight
  belongs here and not to the asset, because two hosts, or two pools, can weigh one asset differently.
- **Equity**: the value of the pool's collateral, plus what its positions are worth, less its loans. A share is worth
  its full price, because it was paid for. A contract is worth only its unrealized profit or loss.
- **Margin user**: what can lose more than was paid for it, and so needs margin. There are two kinds:
  - a **position**: a long or a short in one market, which gains or loses with its price. It can be a contract, a share,
    or a coin bought on margin where the host keeps that as a position;
  - a **loan**: an asset that was borrowed and is owed back with interest, and that is not in a position.
- **Initial margin**: what the pool must have free before a position or a loan is opened.
- **Maintenance margin**: what the pool must keep. When its equity falls below this, the host can start closing
  positions. Some hosts also warn before that point.
- **Leverage**: the ratio a trader chooses for a new buy or sell. It sets how much initial margin it needs: `initial
  margin = notional / leverage`. It does not change the size of a position, its profit, or its maintenance margin.
- **Risk tier**: the host's own rule. A larger position has a higher maintenance rate and a lower maximum leverage.

### Leverage, margin and collateral

These three words are often used for each other. Here each has one meaning, in the API, its comments and the docs:

| Word | Is | Belongs to |
|---|---|---|
| **Leverage** | a ratio that is chosen | a new buy or sell |
| **Margin** | an amount that the host requires | a position or a loan, once it is open |
| **Collateral** | what an account has to meet it | the account |

```mermaid
flowchart LR
  L[Leverage] -->|is chosen for| O[a new buy or sell]
  O -->|opens| P[a position or a loan]
  P -->|needs| M[Margin]
  C[Collateral] -->|must cover| M
```

A buy of 10,000 USD at a leverage of 5 needs 2,000 USD of initial margin. The account's collateral must cover it.

- Leverage has done its work once the order has traded. So a position has margin, and has no leverage of its own.
- Many hosts keep leverage as a setting. It is the leverage that the next order takes. Some hosts let it be changed
  while a position is open.
- Say "initial margin" or "maintenance margin" for an amount. Never say "margin" for collateral, or for leverage.

## The portfolio and the market state

There are two views of an account, and each answers one question.

| View | Question | Has |
|---|---|---|
| Portfolio | What does the account have, and what does it owe? | Wallets, loans and positions |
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
  }
  class Position {
    market
    side
    size
    averageEntryPrice
    unrealizedPnl
  }
  class AssetExposure {
    <<worked out>>
    asset
    long
    short
    net = long - short
  }

  Portfolio "1" *-- "*" Wallet
  Portfolio "1" *-- "*" Loan
  Portfolio "1" *-- "*" Position
  AssetExposure "1" ..> "*" Wallet : long
  AssetExposure "1" ..> "*" Loan : short
  AssetExposure "1" ..> "*" Position : long or short, in its base asset
```

Each thing is in one list, and the list is the one the host itself keeps it in:

| | Wallets | Loans | Positions |
|---|---|---|---|
| Alpaca | cash | cash below zero | shares |
| Bybit, VALR, Binance | coins | borrowed coins | contracts |
| Kraken | balances | | contracts, and spot bought on margin |

An **asset exposure** says how much an account gains or loses when the price of one asset moves. It is worked out from
the three lists, and no host is asked for it. It does not say that the account owns the asset, or can withdraw it.

| | Wallets | Loans | Positions | Long | Short | Net |
|---|---|---|---|---|---|---|
| A share in two listings | | | long 10 in TSLA/USD, short 4 in TSLA/GBP | 10 | 4 | 6 |
| A coin, hedged | 1 BTC | | short 1 in the BTC-USDT perpetual | 1 | 1 | 0 |

- A position counts in its base asset, at its size in units of that asset and not in contracts.
- An inverse contract has a fixed value in the quote asset, so its exposure changes with the price.
- An option is left out, because its exposure is not its size.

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
  class MarginUser

  MarginPool <|-- CrossPool
  MarginPool <|-- IsolatedPool
  CrossPool "*" --> "1..*" Wallet : can use all of
  IsolatedPool "*" --> "1" Wallet : was given an amount from
  CrossPool "1" o-- "*" MarginUser : backs many
  IsolatedPool "1" o-- "1" MarginUser : backs one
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
- A position with no side means that none is open. The position is absent only where the host does not report them, so
  a program knows before its first order which it is.
- A derivative is always on margin, so its collateral and position are directly in its state, with the margin mode
  they are in: cross or isolated.

## Where cross or isolated is chosen

| Chosen on | Seen on |
|---|---|
| The market | contracts on Binance and Hyperliquid |
| The whole account | Bybit |
| Nowhere: the host fixes it | VALR, Alpaca and every spot market, as cross. Some markets on Hyperliquid, as isolated |
| Each order | OKX. Not covered, see below |

- It is described as leverage is: a base that is fixed or a setting, and a scope for the setting.
- An account has one mode in a market at a time. So a market's state has one collateral, one leverage for each
  side and one position.
- A host where each order chooses is used in cross only. A position there in the other mode, opened by another
  program, is listed with its own mode. The market's state is refused while there is one, because it cannot be told
  truthfully.
- Spot margin is cross only.

## Where leverage comes from

It has two layers, and a market has one or both:

1. **The base**: what applies without an order saying anything. It is a setting of the market or the account, or is
   fixed by the host.
2. **The order's choice**: what an order can say for itself alone. It can use the base, use none, or give its own
   ratio.

Where an order has a choice, the market says what an order that makes none takes. In spot it is no leverage, so
nothing is borrowed unless an order says so.

| Market | The base | An order says |
|---|---|---|
| Contracts on Binance, Bybit, Hyperliquid and VALR | a setting | nothing |
| Spot on Alpaca | a setting of the account | nothing |
| Spot margin on Bybit | a setting of the account | the base, or none |
| Spot margin on VALR | fixed | the base, or none |
| Spot margin on Kraken | there is none | its own ratio, or none |

So leverage is in three places, and each has one job:

| Place | Says |
|---|---|
| The market's description | what is possible: the base, what an order can say, and the ratios of each |
| The account's state in the market | the setting now, only where the base is a setting |
| The order | its choice, only where the market gives it one |

A ratio on an order is for that order alone, and changes no setting.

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

## Smaller decisions

- **A share in two listings** is one asset where the host keeps it as one, and two where it does not.
- **A position is behind one pool**, or is isolated. It is never counted in two.
- **A warning level** is not in the model, because not every host gives one.

## Lessons from other libraries

What other trading libraries learned, and what it means here:

- **Money borrowed by an order is not always paid back by the order that closes the trade.** On Bybit spot it stays
  owed, with interest, until it is repaid by a call of its own. So a program that can borrow has a call to repay.
- **Long and short can have different leverage**, in hedging mode with isolated margin. So the setting has a number
  for each side.
- **Setting what is already set is not an error.** Some hosts refuse it, and the plugin then answers as if it had
  worked.
- **Cash, the value of the account and what can be bought are three things.** A wallet has only what the account
  holds, and a pool has the value. What is borrowed is never in a wallet's `available`.
- **The leverage of a market must be readable with no position open**, or a program cannot work out an order's margin.
- **The highest leverage falls as a position grows.** Here `LeverageValues` has the highest of all. Tiers can come
  later.

## In the API

[margin-api.md](margin-api.md) is a draft of what this changes in the API.
