# Assets and markets

How an asset is named, and how a market is told from another. The contract on this branch has it, and the code does not
follow it yet.

## An asset: `CODE.DISCRIMINATOR`

An asset has one name, and on one host a name is always one asset. The name is the same wherever the asset appears: in
an instrument, a wallet, a loan, a fee and every other amount.

| Discriminator | Is | Example |
|---|---|---|
| none | a coin, a stablecoin or a currency of a state | `BTC`, `USDC`, `USD` |
| `SHARE` | a share, or a fund that trades as one | `TSLA.SHARE`, `STX.SHARE` |
| `INDEX` | an index, or another measure of a market | `SPX.INDEX`, `BTCD.INDEX` |
| `COMMODITY` | a commodity | `GOLD.COMMODITY` |
| `PRIVATE` | a company that no stock exchange lists | `OAI.PRIVATE` |
| `XSTOCK` | a token that stands for a share, by its issuer | `AAPL.XSTOCK` |

1. **The discriminator is always there**, whether or not two names clash. So a name does not change when a new asset is
   listed.
2. **The list is closed and is in the contract.** A new one is added there first. The part after the last dot is a
   discriminator only if it is in the list. So `USDC.E` is a code, and in `BRK.B.SHARE` the code is `BRK.B`.
3. **The code is the host's own**, in capitals.
4. **Nobody has to take a name apart.** What an asset is can be read, with the host's own name for it.

The asset catalogue has the same pattern already, as in `MNT.MANTLE`.

## A market: its instrument, with a segment where it has one

| Level | Is | Example |
|---|---|---|
| Host | where the account is | Hyperliquid, or a paper account of it |
| Venue | the exchange whose order books it trades on | Hyperliquid |
| Segment | a named part of the venue, with its own listings | `XYZ` |
| Market | one order book | the Tesla perpetual in `XYZ` |

An **instrument** is the key of a market: a base asset, a quote asset, a type, and a segment where the market is in one.

```diff
 message Instrument {
   string base = 1;
   string quote = 2;
   oneof type { ... }
+  // The part of the venue that lists the market, such as "XYZ". Absent when the market is not in a segment.
+  optional string segment = 9;
 }
```

| Market | Symbol |
|---|---|
| Bitcoin, listed by Hyperliquid | `BTC-USDC-PERP` |
| Tesla, listed by the operator `xyz` | `TSLA.SHARE-USDC-PERP@XYZ` |
| Tesla, listed by the operator `io` | `TSLA.SHARE-USDC-PERP@IO` |
| Ether on Kraken's Bitnomial | `ETH-USD-SPOT@BITNOMIAL` |

1. **Absent is a fact and not a default.** A market that is in a segment is never found by an instrument without it: the
   call is refused, and names no other market.
2. **A segment is the venue's own code**, in capitals, and is the same on each host that trades on the venue.
3. **The venue stays a field of the market's description.** An instrument never names it.
4. **A segment has its own order books.** Two listings of one order book are not two segments.

Most venues have no segments. Binance, Bybit and VALR have none.

Checked live on Hyperliquid: 36 codes are listed by more than one operator, and none is listed twice by one operator. So
an instrument with its segment names every market.

The same share in two segments is one asset in two instruments. Exposure is worked out by asset, so it adds up. A program
that compares a market on two exchanges leaves the segment out of the comparison.

## Two markets with one order book

On Coinbase, `BTC-USDC` is another name for `BTC-USD`: one order book, with a different asset to pay with. Both are markets, to
trade and to read. The venue's market says it in `alias_of`:

| Market | `alias_of` |
|---|---|
| `BTC-USD` | absent |
| `BTC-USDC` | `BTC-USD` |
| `USDT-USDC`, which has its own book | absent |

It is information for a program, which would else count volume twice or trade with itself. A plugin sets it only where the
exchange says so, and never from prices that look the same.

Left until OKX is built: a choice of the asset that pays for an order, `payment_asset`, whose default is the quote asset.
