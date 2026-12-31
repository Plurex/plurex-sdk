# Binance

The provider plugin for Binance. It adds Binance to a gateway as the host `binance`, for your account, and as the venue
`binance`, for market data.

- **Orders:** spot, and the perpetuals of USDⓈ-M and COIN-M.
- **Market data:** the same markets, and the dated futures.
- **API key for market data:** not used. The market data is public, and a key sent with a call is ignored.
- **Conformance:** [CONFORMANCE.md](CONFORMANCE.md).

## Environments

Set `PLUREX_PROVIDER_BINANCE_ENV` to choose one, and use an API key that you made in it.

| Value | Binance's name for it | Funds | Markets |
|---|---|---|---|
| `prod`, the default | Binance | real | spot, USDⓈ-M and COIN-M |
| `demo` | Demo Trading | pretend | spot, USDⓈ-M and COIN-M |
| `test` | Spot Test Network | pretend | spot |

## Components

Binance has three parts, each with its own account: `spot`, `usdm` (USDⓈ-M futures) and `coinm` (COIN-M futures).
The plugin calls them components. It uses every component that the environment has. If your key does not work for all of
them, name the ones to use in `PLUREX_PROVIDER_BINANCE_COMPONENTS`, separated by commas, such as `spot,usdm`.

The address of each component can be set too. [CONFORMANCE.md](CONFORMANCE.md#environments) lists those settings.

## Closed orders with nothing traded

Binance stops listing an order that closed with nothing traded. In spot markets this is 90 days after the order closed,
and in futures markets 3 days after it was placed. Each market says that its closed orders list such an order
`temporarily`, in `untraded_closed_orders_listed`.

## Dated futures

- The plugin does not show your orders and positions in dated futures. You can see these on Binance's own site.
- When you cancel every open order of an account, the orders in dated futures are cancelled too.

## Trigger orders in futures markets

A trigger order in a futures market keeps its order ID when it triggers. Use that ID to read the order, to cancel it
and to list its fills. Binance gives the triggered order a second ID, which you can also use. You see the second ID in
these cases:

- **The fills of a market:** always.
- **The closed orders of a market:** when the order was placed before the time the listing starts from, or when it was
  placed and triggered in different seven-day periods. The periods are counted back from the end of the listing.
- **The open orders:** when the order waited for more than seven days and the gateway was not told what it became. The
  gateway is told when an order stream is open as the order triggers, or when you read the order by its first ID. It
  also happens when Binance does not yet say what the order became. An order stream that starts with the second ID
  goes on using it.

Each listing gives an order once. An order stream reports the fills of an order under one ID only. If the stream has
already used the second ID, it reports the first ID as cancelled with nothing traded.
