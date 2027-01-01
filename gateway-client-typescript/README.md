# Plurex

The TypeScript client of the [Plurex SDK](https://github.com/Plurex/plurex-sdk): one trading API for many exchanges.

It needs Node.js 22.18 or later, and does not run in a browser.

## Install

```
npm install @plurex/sdk
```

The package is an ES module, so your program must be one too. Use `"type": "module"` in its `package.json`, or give the
file a name that ends in `.mts`.

## A first call

First [start a gateway](https://github.com/Plurex/plurex-sdk#quick-start) on your own machine. Then list the
exchanges you can trade on. This needs no API key:

```typescript
import { createGrpcTransport, GatewayClient } from "@plurex/sdk";

const gateway = new GatewayClient(createGrpcTransport({ baseUrl: "http://localhost:7070" }));
for (const host of (await gateway.hosts.listHosts({})).items) {
  console.log(host.id);
}
```

## Use an account

Give the gateway client your API key, its secret and the ID of the exchange:

```typescript
import { ApiKeyCredential } from "@plurex/sdk";

const credential = new ApiKeyCredential(
  "bybit",
  process.env.BYBIT_API_KEY,
  process.env.BYBIT_API_SECRET,
);

const account = gateway.account(credential);
for (const wallet of (await account.listWallets({})).items) {
  console.log(wallet.asset, wallet.available);
}
```

The client sends the key with each call, and the gateway does not store it.

For a [paper account](https://docs.plurex.io/quickstart/paper), use the ID of a paper exchange, such as `bybit-paper`,
and the paper account's key.

## Learn more

- [Examples](https://github.com/Plurex/plurex-sdk/tree/main/gateway-client-typescript/examples)
- [Using a client](https://docs.plurex.io/gateway/clients): the services, credentials and errors
- [Guides](https://docs.plurex.io/guides/orders) to orders, accounts and market data
- [API reference](https://docs.plurex.io/api-reference/overview)

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
