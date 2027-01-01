# Paper trading

The provider plugin for paper trading. It adds the paper hosts of Plurex Cloud to a gateway, so your program trades on
paper and on your exchanges at one address. It has no settings.

- A paper host behaves as a real exchange does: `bybit-paper` is modelled on `bybit`.
- Its markets trade on the venue of that exchange, so their market data is the exchange's own. The plugin adds no venue,
  so to read market data, also load the plugin of the exchange. A paper API key is never used for market data.
- A paper account needs a paper API key, which you make at [app.plurex.io](https://app.plurex.io). A paper API key
  starts with `plxp_`. The gateway refuses a call to a paper host with any other key.
- When the gateway starts, the plugin asks Plurex Cloud for the list of paper hosts. That request carries no key.

A program can also call Plurex Cloud directly, at `app.plurex.io:443`, with no gateway.
