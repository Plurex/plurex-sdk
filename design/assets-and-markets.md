# Assets and markets

How an asset is named, and how a market is told from another. It is a draft for review, and nothing here is built.

## An asset: `CODE.DISCRIMINATOR`

An asset has one name, and on one host a name is always one asset. The name is the same wherever the asset appears: in
an instrument, a wallet, a loan, a fee and every other amount.

| Discriminator | Is | Example |
|---|---|---|
| none | a coin, a stablecoin or a currency of a state | `BTC`, `USDC`, `USD` |
| `SHARE` | a share, or a fund that trades as one | `TSLA.SHARE`, `STX.SHARE` |
| `INDEX` | an index | `SPX.INDEX` |
| `COMMODITY` | a commodity | `GOLD.COMMODITY` |
| `XSTOCK` | a token that stands for a share, by its issuer | `AAPL.XSTOCK` |

1. **The discriminator is always there**, whether or not two names clash. So a name does not change when a new asset is
   listed.
2. **The list is closed and is in the contract.** A new one is added there first. The part after the last dot is a
   discriminator only if it is in the list. So `USDC.E` is a code, and in `BRK.B.SHARE` the code is `BRK.B`.
3. **The code is the host's own**, in capitals.
4. **Nobody has to take a name apart.** What an asset is can be read, with the host's own name for it.

The asset catalogue has the same pattern already, as in `MNT.MANTLE`.

Not settled: what a company that is not listed is, such as `OAI` on Hyperliquid, and a measure such as `BTCD`.

## A market: an instrument on a venue

- An **instrument** is what is traded: a base asset, a quote asset and a type.
- A **venue** is where: one place with its own order book and its own prices.
- A **market** is an instrument on a venue.

Most hosts are one venue, and there an instrument is enough. Some hosts have several:

| Host | Its venues |
|---|---|
| Hyperliquid | its own markets, and one for each operator: `xyz`, `para`, `io` |
| Kraken spot | international, and Bitnomial |

Checked live on Hyperliquid: 36 codes are listed by more than one operator. None is listed twice by one operator. So the
instrument and the venue together name every market.

The same share at two operators is one asset and one instrument, in two markets. So its exposure adds up, and its prices
can be compared.

The test is the order book. Two markets that share one book are not on two venues.

In the contract, a venue is already named beside the instrument in each call for market data, and `Market` has its
`venue_id`. `Host.venue_ids` can have several. What an account does names the instrument alone: orders, fills, positions,
the state of a market and its settings.
