# Bybit

The provider plugin for Bybit. You can trade spot and perpetuals, and read their market data and that of dated futures.

Set `PLUREX_PROVIDER_BYBIT_ENV` to choose where it trades, and use an API key that you made there:

| Value | Bybit's name for it | Funds | Market data streams |
|---|---|---|---|
| `prod`, the default | Bybit | real | yes |
| `demo` | Demo Trading | pretend | no |
| `test` | Testnet | pretend | yes |

Settings and other details are in [the documentation](https://docs.plurex.io/gateway/providers). How the plugin is
tested is in [CONFORMANCE.md](CONFORMANCE.md).
