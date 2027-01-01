# The asset catalogue

The asset catalogue gives each asset one identifier that is the same on every exchange, together with what is known
about the asset. For example, `BTC` is Bitcoin whichever exchange you call. The catalogue is a list that we maintain.
It is built from the market lists of every exchange that the SDK has a provider plugin for, and it is released as
the jar `io.plurex.sdk:assets`.

A gateway does not change an exchange's names. Each host reports its markets, balances, orders and fills under its
own names for assets, and expects the same names in requests. To translate between hosts, ask the catalogue, which is
separate from the hosts. It tells you which asset a host's name stands for, and what another host calls that asset. A
gateway serves it as `AssetService` when it has the asset catalogue's plugin, which the `-all` image includes.

## Why it is needed

Each exchange names assets its own way. A program that is written once and works with every exchange cannot rely on
names whose meaning changes from one exchange to the next.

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

- **One identifier for an asset.** A balance of `GNT` on VALR and a market in `GLM` on Binance are found to be the
  same asset, `GLM`, and a program can rely on that.
- **The name to use on each host.** For an asset and a host, the catalogue gives the name that host uses in a spot
  market, a perpetual, a future or an option.
- **No wrong match.** An exchange's name is matched to an asset only where we have confirmed which asset the name
  stands for on that exchange. If a name has not been confirmed, and it is also the identifier of some asset, it is
  not treated as that asset.
- **Each host keeps its exchange's names.** No market is left out because of its name, and a balance or a fill shows
  the name that the exchange's own pages use.
- **What an asset is.** The catalogue records each asset's category. For a stablecoin, it also records the asset that
  the stablecoin is pegged to.
- **Nothing to configure.** The catalogue is inside the plugin's jar. A gateway fetches nothing to have it.
- **A record of what is left out, and why.** Every name that the catalogue leaves out on purpose is listed, with the
  reason it is left out.

## What an identifier is

An identifier is either a ticker on its own, or a ticker followed by a dot and a qualifier. Apart from the dot, it is
made of uppercase letters and digits. An identifier is at most 32 characters long.

| Kind | Identifier | Example |
|---|---|---|
| A fiat currency | its ISO 4217 code. No other kind of asset uses one | `USD`, `ZAR` |
| A crypto asset | its ticker | `BTC`, `PEPE` |
| A crypto asset whose ticker is already taken | the ticker, a dot and a qualifier | `MNT.MANTLE`, because `MNT` is a currency's code |

An identifier never changes, and it is never reused for another asset. The first crypto asset that is given a ticker
as its identifier keeps it. A currency's code is kept for the currency, whether or not the catalogue holds it yet.

## What an asset's record holds

The catalogue is the file [`catalogue.json`](src/main/resources/io/plurex/sdk/assets/catalogue.json), which holds one
asset on each line:

```json
{"id":"BTC","category":"CRYPTO","on":["binance","bybit","valr"]}
{"id":"USDT","category":"STABLECOIN","stableFor":"USD","on":["binance","bybit","valr"]}
{"id":"GLM","category":"CRYPTO","on":["binance","bybit","valr"],"names":{"valr":["GNT"]}}
{"id":"RAY","category":"CRYPTO","on":["binance","bybit"],"names":{"binance":["RAY","RAYSOL"],"bybit":["RAYDIUM"]},"byKind":{"binance":{"spot":"RAY","perpetual":"RAYSOL"}}}
```

| Field | What it is |
|---|---|
| `id` | the identifier |
| `category` | `FIAT`, `CRYPTO` or `STABLECOIN` |
| `stableFor` | for a stablecoin, the identifier of the asset that the stablecoin is pegged to |
| `on` | the providers the asset is confirmed on: for each of them, we have confirmed which of that provider's names stand for this asset |
| `names` | for each provider that does not use the identifier alone, every name that provider uses or has used for the asset. The order of the names has no meaning |
| `byKind` | for each provider with more than one name, the name it uses in each kind of market: `spot`, `perpetual`, `future` or `option`. The name on `spot` is also the name in a balance, a deposit and a withdrawal. A kind of market in which the provider was never seen to list the asset is left out |

The record does not hold an asset's decimals. Each exchange chooses how many decimal places it uses for an amount,
and they differ: one uses 8 places for `ETH` and another uses 18. The sizes and prices an order can have are in the
market's order rules, which a gateway gives with each market.

A provider's names for an asset are the ones in `names`. Where `names` has no entry for a provider in `on`, that
provider uses the identifier and nothing else. A provider that uses one name in every kind of market has no entry in
`byKind`. We do not set `byKind` by hand. The refresh, the tool that keeps the catalogue up to date, fills it in from
the exchanges' market lists.

Two more files go with the catalogue:

- [`ranking.json`](src/main/resources/io/plurex/sdk/assets/ranking.json) is the order in which to show assets, for
  example in a list of markets. The assets that markets are quoted in come first. It is in the jar.
- [`left-as-is.json`](left-as-is.json) lists every name that is deliberately left out of the catalogue, with the
  name's provider and the reason it is left out. It is in the repository and not in the jar.

## What is left out

Where a name is not plainly a crypto asset or a fiat currency, it is left as it is: the name keeps the exchange's own
spelling, and it is not put in the catalogue. This covers:

- **An exchange's own unit**, such as `1000PEPE`.
- **Anything that is not crypto**: a share, a fund, a currency pair such as `EURUSD`, a commodity such as `XAU`, or
  an index. Binance and Bybit say which of their markets are on these.
- **A token of a share**, such as `TSLAB` on Binance and `TSLAX` on VALR. No exchange marks these. The refresh
  finds one when its name is a share's ticker with a few characters added and its price is the share's price, and a
  reviewer then decides.
- **A leveraged token.**
- **A name that cannot be an identifier**, such as one that uses characters other than A to Z and 0 to 9.

Shares, funds, currency pairs, commodities and indices are left out for now. A share's ticker means something only on
the market where the share is listed, so the ticker alone would not say which share it is.

## Asking a gateway

A gateway that has the asset catalogue's plugin serves `plurex.assets.v1.AssetService`. The `-all` image holds the
plugin. With an image that has no plugin, mount the jar `plurex-gateway-extension-assets-<version>-plugin.jar` at
`/plugins` beside the provider plugins. A gateway without the plugin fails each of these calls with `UNIMPLEMENTED`.
No call here takes a credential.

| Call | What it answers |
|---|---|
| `FindAsset` | the asset that a name stands for on a host. The answer has no asset if the name is not confirmed as one on that host |
| `FindName` | the name a host uses for an asset in markets of one instrument type. Ask for the spot type to get the name in a balance. The answer has no name if the catalogue has none |
| `GetAsset` | one asset, by its identifier. It fails with `NOT_FOUND` if there is no such asset |
| `ListAssets` | every asset, in order of identifier, in pages |

`FindAsset` and `FindName` take the ID of a host, the same ID that the hosts' calls take. The catalogue is inside
the plugin, so the gateway answers for an exchange's host whether or not it has that exchange's provider plugin. A
paper host uses the names of its model host, so the gateway answers for any paper host that it lists, using those names.
A call fails with `NOT_FOUND` for a host that the gateway does not list and the catalogue has no names for.

To find what another host calls an asset that you hold on one host, ask twice. In Kotlin, with the client:

```kotlin
val client = GatewayClient(channel)

// VALR calls Golem GNT.
val asset = client.assets.findAsset(findAssetRequest { hostId = "valr"; name = "GNT" }).asset

// asset.id is "GLM". What does Binance call it on a spot market?
val onBinance =
    client.assets.findName(
        findNameRequest { hostId = "binance"; assetId = asset.id; type = InstrumentType.INSTRUMENT_TYPE_SPOT })
```

A name with no asset is a normal answer, not an error. `FindAsset` gives no asset for `CAT` on Binance, because there
it is a contract on the shares of Caterpillar, although `CAT` is the identifier of a coin. It also gives none for a
name the catalogue leaves out, such as `1000PEPE`, or for a name that an exchange listed after the catalogue was
built.

## Reading the jar

A program on the JVM can read the catalogue without a gateway, from the jar `io.plurex.sdk:assets`. The jar takes a
provider's ID where a gateway takes a host's ID.

```kotlin
val catalogue = AssetCatalogue.load()

catalogue.assetOf("valr", "GNT")                           // the asset GLM, or null
catalogue.nameOn("binance", "RAY", MarketKind.PERPETUAL)   // "RAYSOL", or null
catalogue.namesOn("binance", "RAY")                        // ["RAY", "RAYSOL"], or null
catalogue.byIdentifier("BTC")                              // the asset, or null
catalogue.find("GNT")                                      // every asset with GNT as its identifier or as a provider's name
```

`assetOf` gives null for a name that is not confirmed as an asset on that provider. This prevents a wrong
match: `CAT` on Binance is not the coin `CAT`. `nameOn` and `namesOn` give null for an asset that is not confirmed on
the provider, and `nameOn` also gives null where the provider has more than one name for the asset and
was never seen to list it in that kind of market.

## How it is kept up to date

The refresh is the module [`assets-refresh`](../assets-refresh), which is not released. It reads every exchange's
public market lists through each provider plugin's own client. Reading these lists needs no API key.

```
./gradlew :assets-refresh:observe        # every market each exchange lists, into assets-refresh/workspace/observed
./gradlew :assets-refresh:consolidate    # the names into the catalogue, and a review of what the rules did not decide
```

Each name an exchange uses is decided once, and the decision is called the name's verdict. A verdict is one of three:
the name is mapped to an asset, the name is made a new asset, or the name is left as it is, with a reason. A refresh
looks only at names that have no verdict yet, so no name is decided twice. Mapping a provider's name to an asset is
what confirms the asset on that provider and puts the provider in the asset's `on`.

- **Rules decide what is plain.** If the exchange says a name is a contract on a share, the name is left as it is. If a
  name is an asset's identifier and its price is that asset's price, the name is that asset. A name that matches nothing
  becomes a new crypto asset.
- **Price tells two coins apart.** If the same ticker has prices far apart on two exchanges, it is two coins, or a coin
  and a multiple of that coin. Prices are read from markets quoted in US dollars or in a dollar stablecoin, and two
  prices agree if they are within five percent of each other. Spot prices are compared with spot prices, and perpetual
  prices with perpetual prices.
- **One moment is not enough to call a name another name of an asset.** Two different coins can have the same price
  for a moment. A name that matches nothing is put to review as a possible other name of an asset only if, at two
  refreshes, its price was within half a percent of that asset's price and its change over the last 24 hours was within
  one percentage point of the asset's. After the first of the two refreshes the name waits: it is not made an asset,
  and it is not put to review. If the price or the day's change does not hold, the name becomes its own asset.
  Binance and Bybit give the change over the last 24 hours. VALR does not, so a name on VALR is judged by its price at
  the two refreshes. The workspace's `sightings.json` holds what the last refresh saw.
- **A person or an agent decides the rest.** A possible stablecoin, a possible other name of an asset, or a ticker
  that is a currency's code is written to `workspace/review.md`, with what the rules found and a suggested verdict.
  The reviewer writes the verdicts in `workspace/verdicts.json`, and the next run applies them.
- **Nothing is removed.** An asset that is delisted keeps its entry in the catalogue, because orders and fills
  still name it.

`catalogue.json`, `ranking.json` and `left-as-is.json` are committed to the repository. The workspace is not. A
second run on the same observed markets changes nothing, so the diff a refresh makes is exactly what it decided.
Tests check the catalogue's rules against the committed files.
