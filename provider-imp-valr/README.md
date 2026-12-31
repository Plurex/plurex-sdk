# VALR

The provider plugin for VALR. It adds VALR to a gateway as the host `valr`, for your account, and as the venue `valr`,
for market data.

- **Orders:** spot and perpetuals.
- **Market data:** the same markets.
- **API key for market data:** optional, and gives fresher data. See [below](#market-data-with-an-api-key).
- **Conformance:** [CONFORMANCE.md](CONFORMANCE.md).

## Environments

VALR has one environment, `prod`, with real funds. The plugin uses it with nothing set.

## Market data with an API key

You can read VALR's market data with no API key. If you send your VALR key with the call, this changes:

| | With no key | With your key |
|---|---|---|
| an order book, or recent trades | can be up to half a minute old | current |
| a stream | VALR closes it after fifteen minutes | has no fifteen-minute limit |

Give the key when you make the venue's client, which is `gateway.venue("valr", credential)` in Python. A key that has
only View access is enough.

## Closed orders with nothing traded

VALR does not say how long it lists an order that closed with nothing traded. Each market says that its closed orders
list such an order `temporarily`, in `untraded_closed_orders_listed`.

## Transactions of a perpetual

VALR does not say which order a fee or a profit in a perpetual belongs to. Such a transaction has no `order_id` and no
`instrument`.
