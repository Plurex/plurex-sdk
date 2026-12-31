# Bybit

The provider plugin for Bybit. It adds Bybit to a gateway as the host `bybit`, for your account, and as the venue
`bybit`, for market data.

- **Orders:** spot, and the linear and inverse perpetuals.
- **Market data:** the same markets, and the dated futures.
- **API key for market data:** not used. The market data is public, and a key sent with a call is ignored.
- **Conformance:** [CONFORMANCE.md](CONFORMANCE.md).

## Environments

Set `PLUREX_PROVIDER_BYBIT_ENV` to choose one, and use an API key that you made in it.

| Value | Bybit's name for it | Funds | Streams of market data |
|---|---|---|---|
| `prod`, the default | Bybit | real | yes |
| `demo` | Demo Trading | pretend | no |
| `test` | Testnet | pretend | yes |

## Closed orders with nothing traded

Bybit lists an order that closed with nothing traded for 24 hours, and only when it was placed in the last 7 days. After
that, read the order by its ID. Each market says that its closed orders list such an order `temporarily`, in
`untraded_closed_orders_listed`.
