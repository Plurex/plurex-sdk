# The asset catalogue

The asset catalogue gives each asset one identifier that is the same on every exchange, together with what is known
about the asset. For example, `BTC` is Bitcoin whichever exchange you call. The catalogue is a list that we maintain.
It is built from the market lists of every exchange that the SDK has a provider plugin for, and it is released as
the jar `io.plurex.sdk:assets`.

The catalogue is built, and so is the refresh, the tool that keeps it up to date. The provider plugins do not use
the catalogue to translate names yet, so a gateway gives each exchange's own names. The API has no call that serves
the catalogue yet.

## Why it is needed

Each exchange names assets its own way. A program written once to work with every exchange cannot work from names
whose meaning changes from one exchange to the next.

- **One asset, different names.** Binance calls the Beam token `BEAMX`, and Bybit calls it `BEAM`. VALR lists Golem
  as `GNT`, and the other exchanges list it as `GLM`.
- **One name, different assets.** `CAT` is a coin on Bybit. On Binance, `CAT` is a contract on the shares of
  Caterpillar.
- **One asset, two names on one exchange.** Binance calls Raydium `RAY` on its spot market and `RAYSOL` on its
  perpetual.
- **A name that is not an asset.** `1000PEPE` is a unit that a perpetual is quoted in. Its price is the price of a
  thousand `PEPE`.

Without a catalogue, every program that compares exchanges, or moves assets between them, has to keep its own table
of these cases. It also has to keep that table up to date as exchanges list assets and rename them.

## What it gives you

- **The same identifier everywhere.** A balance of `BTC` on one exchange and a market in `BTC` on another exchange
  are the same asset, and a program can rely on that.
- **No wrong match.** An exchange's name is translated only where we have confirmed which asset the name stands for
  on that exchange. If a name has not been confirmed, and it is also the identifier of some asset, it is not treated
  as that asset.
- **What an asset is.** The catalogue records each asset's category. For a stablecoin, it also records the asset
  whose value the stablecoin is held to.
- **Nothing to configure.** The catalogue is inside the jar. A gateway fetches nothing to have it.
- **A record of what is left out, and why.** Every name that the catalogue leaves out on purpose is listed, with the
  reason it is left out.

## What an identifier is

An identifier is either a ticker on its own, or a ticker followed by a dot and a qualifier. Apart from the dot, it is
made of uppercase letters and digits. The whole identifier is 32 characters long at most.

| Kind | Identifier | Example |
|---|---|---|
| A fiat currency | its ISO 4217 code. No other asset is given one | `USD`, `ZAR` |
| A crypto asset | its ticker | `BTC`, `PEPE` |
| A crypto asset whose ticker is already taken | the ticker, a dot and a qualifier | `MNT.MANTLE`, because `MNT` is a currency's code |

An identifier never changes, and it is never reused for another asset. The first crypto asset to be given a ticker
as its identifier keeps it. A currency's code is kept for the currency, whether or not the catalogue holds it yet.

## What an asset's record holds

The catalogue is the file [`catalogue.json`](src/main/resources/io/plurex/sdk/assets/catalogue.json), which holds one
asset on each line:

```json
{"id":"BTC","category":"CRYPTO","on":["binance","bybit","valr"]}
{"id":"USDT","category":"STABLECOIN","stableFor":"USD","on":["binance","bybit","valr"]}
{"id":"GLM","category":"CRYPTO","on":["binance","bybit","valr"],"names":{"valr":["GNT"]}}
{"id":"RAY","category":"CRYPTO","on":["binance","bybit"],"names":{"binance":["RAY","RAYSOL"],"bybit":["RAYDIUM"]}}
```

| Field | What it is |
|---|---|
| `id` | the identifier |
| `category` | `FIAT`, `CRYPTO` or `STABLECOIN` |
| `stableFor` | for a stablecoin, the identifier of the asset whose value the stablecoin is held to |
| `on` | the providers the asset is confirmed on: for each of them, we have confirmed which of that provider's names stand for this asset |
| `names` | for each provider that does not use the identifier alone, the names that provider uses for the asset. The first is the provider's name for the asset itself, as it appears in a balance |

The record does not hold an asset's decimals. How many decimal places an amount is accounted in is each exchange's
own choice, and exchanges differ: one accounts `ETH` in 8 places and another in 18. A market's steps, which a
gateway gives with the market, say what an order can be.

A provider's names for an asset are the ones in `names`. Where `names` has no entry for a provider in `on`, that
provider uses the identifier and nothing else.

Two more files go with the catalogue:

- [`ranking.json`](src/main/resources/io/plurex/sdk/assets/ranking.json) is the order to show assets in, as in a
  list of markets: the assets that markets are quoted in come first. It is in the jar.
- [`left-as-is.json`](left-as-is.json) lists every name that is deliberately left out of the catalogue, with the
  name's provider and the reason it is left out. It is in the repository and not in the jar.

## What is left out

Where a name is not plainly a crypto asset or a fiat currency, it is left as it is: the name keeps the exchange's own
spelling, and it is not put in the catalogue. This covers:

- **An exchange's own unit**, such as `1000PEPE`.
- **Anything that is not crypto**: a share, a fund, a currency pair such as `EURUSD`, a commodity such as `XAU`, or
  an index. Binance and Bybit say which of their markets are on these.
- **A token of a share**, such as `TSLAB` on Binance and `TSLAX` on VALR. No exchange marks these. One is found
  because its name is a share's ticker with a few characters added, at the share's price, and it is then decided in
  review.
- **A leveraged token.**
- **A name that cannot be an identifier**, such as one that uses characters other than A to Z and 0 to 9.

Leaving out shares, funds, currency pairs, commodities and indices is temporary. A share's ticker has a meaning only on
the market where the share is listed, so a share will have a qualified identifier: a ticker, a dot and a qualifier. How
that identifier is formed is not designed yet.

## Using it

```kotlin
val catalogue = AssetCatalogue.load()

catalogue.byIdentifier("BTC")              // the asset, or null
catalogue.find("GNT")                      // every asset the text is the identifier or a provider's name of
catalogue.identifierOf("valr", "GNT")      // "GLM"
catalogue.nameOn("valr", "GLM")            // "GNT"
catalogue.namesOn("binance", "RAY")        // ["RAY", "RAYSOL"]
```

Translating a provider's name into an identifier with `identifierOf` has three outcomes:

| The name, for that provider | `identifierOf` gives |
|---|---|
| is recorded for an asset | that asset's identifier |
| is not recorded for any asset, and is not any asset's identifier | the name, unchanged |
| is not recorded for any asset, and is the identifier of an asset that is not confirmed on that provider | null |

The last outcome is the guard against a wrong match. `CAT` on Binance is not the coin `CAT`, so it has no
translation, and a plugin that translates by the catalogue leaves out the markets under that name.

`nameOn` and `namesOn` translate the other way, from an identifier to a provider's names, by the same rule. They
give null for an asset that is not confirmed on the provider, and give back an identifier that is no asset's.

## How it is kept up to date

The refresh is the module [`assets-refresh`](../assets-refresh), which is not released. It reads every exchange's
public market lists through each provider plugin's own client. Reading these lists needs no API key.

```
./gradlew :assets-refresh:observe        # every market each exchange lists, into assets-refresh/workspace/observed
./gradlew :assets-refresh:consolidate    # the names into the catalogue, and a review of what the rules did not decide
```

Each name an exchange uses is decided once, and that decision is the name's verdict. A verdict is one of three: the
name is mapped to an asset, the name is made a new asset, or the name is left as it is, with a reason. A refresh asks
only about names that have no verdict yet, so no decision is made twice. Mapping a provider's name to an asset is
what confirms the asset on that provider and puts the provider in the asset's `on`.

- **Rules decide what is plain.** If the exchange says a name is on a share, the name is left as it is. If a name is
  an asset's identifier and its price is that asset's price, the name is that asset. A name that matches nothing
  becomes a new crypto asset.
- **Price tells two coins apart.** If the same ticker has prices far apart on two exchanges, it is two coins, or a coin
  and a multiple of that coin. Prices are read from markets quoted in US dollars or in a dollar stablecoin, and two
  prices agree if they are within five percent of each other. Spot prices are compared with spot prices, and perpetual
  prices with perpetual prices.
- **One moment is not enough to call a name another name of an asset.** Two coins can share a price for a moment.
  A name that matches nothing is asked of as a possible other name only if an asset had its price at two refreshes,
  to within half a percent, and moved as it did over the last 24 hours, to within one percentage point. At the first
  of the two the name waits: it is not made an asset and not asked of. If the price or the day's change does not
  hold, the name becomes its own asset. Binance and Bybit give the change over the last 24 hours. VALR does not, so
  a name on VALR is judged by its price at the two refreshes. The workspace's `sightings.json` holds what the last
  refresh saw.
- **A person or an agent decides the rest.** A possible stablecoin, a possible other name of an asset, or a ticker
  that is a currency's code is written to `workspace/review.md`, with what the rules found and a suggested verdict.
  The reviewer writes the verdicts in `workspace/verdicts.json`, and the next run applies them.
- **Nothing is taken out.** An asset that is delisted keeps its entry in the catalogue, because orders and fills
  still name it.

`catalogue.json`, `ranking.json` and `left-as-is.json` are committed to the repository. The workspace is not. A
second run on the same observed markets changes nothing, so the diff a refresh makes is exactly what it decided.
Tests check the catalogue's rules against the committed files.
