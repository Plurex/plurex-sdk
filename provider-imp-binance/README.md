# Binance

The provider plugin for Binance. You can trade spot and perpetuals, and read their market data and that of dated
futures.

Set `PLUREX_PROVIDER_BINANCE_ENV` to choose where it trades, and use an API key that you made there:

| Value | Binance's name for it | Funds | Markets |
|---|---|---|---|
| `prod`, the default | Binance | real | spot, USDⓈ-M and COIN-M |
| `demo` | Demo Trading | pretend | spot, USDⓈ-M and COIN-M |
| `test` | Spot Test Network | pretend | spot |

> The plugin does not show your orders and positions in dated futures. If you cancel every open order of an account,
> those orders are cancelled too.

Binance keeps your money for each kind of market apart. Each wallet says which it belongs to in its `group`: `SPOT`,
`USDM_FUTURES` or `COINM_FUTURES`.

Settings and other details are in [the documentation](https://docs.plurex.io/gateway/providers). How the plugin is
tested is in [CONFORMANCE.md](CONFORMANCE.md).
