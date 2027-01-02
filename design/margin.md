# Margin, collateral and leverage

This is the domain behind the API: what the things are, and how they relate, on every exchange. It is not the API. A
name here can differ from a message in the API, and the last section says where they differ today. It is a draft.

## The model

```mermaid
classDiagram
  direction TB

  class Account
  class Wallet {
    net = held - owed
  }
  class Held {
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
  Wallet "*" --> "1" Asset : is for
  Wallet "1" *-- "1" Held
  Wallet "1" o-- "*" Loan : owes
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

- **Wallet**: what an account has of one asset: what it holds, what it owes, and the net of the two. Part of what it
  holds can be reserved, for an open order or a transfer out. What is held is never below zero. The net can be.
- A wallet belongs to an asset and not to a market, so it does not matter what the asset was bought with. A share that
  an account owns is in a wallet too.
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

## What a wallet is made of

What an account holds or owes of an asset can come from several things, and a host can report each of them. A wallet
gives the amounts, and each of its two parts can list its sources.

```mermaid
classDiagram
  direction LR

  class Wallet {
    asset
    net = held - owed
  }
  class Held {
    amount
    available
  }
  class Owed {
    amount
  }
  class Source {
    <<abstract>>
    amount
  }
  class Position {
    market
    averageEntryPrice
    unrealizedPnl
  }
  class Loan {
    interest
    rate
  }
  class Lending {
    interest
    rate
  }

  Wallet "1" *-- "1" Held : held
  Wallet "1" *-- "0..1" Owed : owed
  Held "1" o-- "*" Source : a long position, or lending
  Owed "1" o-- "*" Source : a short position, or a loan
  Source <|-- Position
  Source <|-- Loan
  Source <|-- Lending
```

| Source | Under held | Under owed |
|---|---|---|
| Position | long: bought in one market, at an average entry price | short: borrowed and sold in one market |
| Loan | | borrowed, by the account or by an order |
| Lending | lent out or staked. It is still the account's, and is not available | |

An example, where a broker keeps two listings of one share apart:

| TSLA | Amount | Sources |
|---|---|---|
| Held | 10 | a position of 10 in TSLA/USD at 250 USD |
| Owed | 4 | a position of 4 in TSLA/GBP at 200 GBP |
| Net | 6 | |

- A position needs no side of its own: under held it is long, and under owed it is short.
- Sources explain an amount, and are never added to it. Together they are at most the amount. The rest has no source
  that the host reports, such as a deposit.
- Interest and its rate belong to each loan, because two loans of one asset can have different terms.
- A position is listed once, in the wallet of its base asset. What it did to the quote asset is in the quote asset's
  wallet.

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

The state answers three questions: what can a new order use, what is held, and what is owed. A spot market is always
spot. Margin is something an account can have there as well, beside its balances.

```mermaid
classDiagram
  direction LR

  class MarketState {
    <<abstract>>
    market
  }
  class Spot
  class Derivative
  class AssetBalance {
    available
  }
  class SpotMargin
  class MarketCollateral {
    total
    available
  }
  class Loan {
    owed
    interest
  }
  class MarketPosition {
    longSide 0..1
    shortSide 0..1
  }

  MarketState <|-- Spot
  MarketState <|-- Derivative
  Spot "1" *-- "2" AssetBalance : base and quote
  Spot "1" *-- "0..1" SpotMargin : margin
  SpotMargin "1" *-- "1" MarketCollateral
  SpotMargin "1" *-- "0..2" Loan : in base and quote
  SpotMargin "1" *-- "0..1" MarketPosition
  Derivative "1" *-- "1" MarketCollateral
  Derivative "1" *-- "1" MarketPosition
```

What is present says what the account can do:

| In the state | Means | Seen on |
|---|---|---|
| No margin | The account cannot borrow here | plain spot |
| Margin, no position | What is bought goes to a wallet, and the loan is on the account | Bybit, VALR, Binance margin |
| Margin and a position | What is bought on margin is kept in the position, apart from the wallets | Kraken, some OKX accounts |

- A position is inside the margin, because a spot position exists only on margin.
- A position with no side means that none is open. It is there all the same, as in a derivative market, so that a
  program knows before its first order where the asset will go. Reduce only has a meaning only where there is a
  position.
- A balance is what the account owns. What it could borrow is not in it: that follows from the collateral.
- A loan on the account is shown in every market of its asset. Loans cannot be added up across markets.
- A position's own loan is shown with the position.

## Where leverage is chosen

| Chosen on | Seen on |
|---|---|
| Each order | Kraken spot margin |
| The market | contracts on Binance, Bybit and Hyperliquid |
| The market, for cross and isolated apart | OKX |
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

1. **Is Kraken's spot position a source of a wallet?** The asset bought would be in a wallet kept apart, with the
   position as its source, and the money borrowed would be a loan in the quote asset's wallet.
2. **Can a market hold a cross and an isolated position at once?** On OKX it seems so. The state above has
   one of each side.
3. **When are two listings of one share one asset?** Where a broker keeps them apart, they cannot be one wallet.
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
