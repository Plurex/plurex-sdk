# Plurex

The TypeScript client of the Plurex SDK.

Plurex is one trading API for many exchanges and brokers. You run the gateway on your own machine, and your program
calls it over gRPC. This package holds the TypeScript code generated from the API, and a thin layer over it that does
two things:

- it sends your credential with each call on an account;
- it reads the error that a failed call carries.

It needs Node.js 22.18 or later. It does not run in a browser.

## Install

```
npm install @plurex/sdk
```

The package is an ES module, so your program must be one too: `"type": "module"` in its `package.json`, or a file whose
name ends in `.mts`.

## A first call

Start a gateway first. The [Plurex SDK](https://github.com/Plurex/plurex-sdk#starting-a-gateway) says how. Your
program connects to it at `localhost:7070`.

A host is an exchange or a broker that holds accounts and executes their orders. Listing the hosts of a gateway needs
no API key:

```typescript
import { createGrpcTransport, GatewayClient } from "@plurex/sdk";

const gateway = new GatewayClient(createGrpcTransport({ baseUrl: "http://localhost:7070" }));
for (const host of (await gateway.hosts.listHosts({})).items) {
  console.log(host.id);
}
```

Node.js runs a TypeScript file as it is: `node first-call.ts`.

The transport holds the connection. Make one and keep it: each client you make over it shares its connection.

`GatewayClient` gives you the services of the API:

| You use | For |
|---|---|
| `gateway.hosts` | the hosts, and the markets of each |
| `gateway.venues` | the venues, their markets and their market data |
| `gateway.venuesWith(credential)` | the same, for a venue that takes an API key |
| `gateway.account(credential)` | reading and trading one account |
| `gateway.paperAccount(credential)` | adding and removing the funds of a paper account, and choosing its fees |
| `gateway.assets` | the asset catalogue: which asset a host's name stands for, and what another host calls it |

The types of the requests and responses, and the enums, are in `@plurex/sdk/execution/hosts/v1`,
`@plurex/sdk/execution/venues/v1`, `@plurex/sdk/paper/v1` and `@plurex/sdk/assets/v1`. What they share, such as
`Instrument` and `ErrorDetail`, is in `@plurex/sdk/common/v1`.

- You give a call a plain object. To make a message by itself, use `create` with the message's schema, as in
  `create(InstrumentSchema, { base: "BTC", quote: "USDT", type: { case: "perp", value: {} } })`.
- An optional field is `undefined` when it is not set.
- A field that holds one of several variants has a `case`, which names the variant, and a `value`. TypeScript knows the
  type of the `value` once your program has checked the `case`.
- Prices, sizes and amounts are strings. Read them with a decimal library such as
  [decimal.js](https://www.npmjs.com/package/decimal.js), because a `number` cannot hold every decimal exactly.
- A time is a `Timestamp`. `timestampDate` makes a `Date` of it, and `timestampFromDate` makes one from a `Date`.
- A call that streams is read with `for await`. Leaving the loop closes the stream.

## The credential

A credential is an API key, its secret, and the ID of the provider the key is held with, such as `bybit`. A call on an
account carries the credential of that account. You keep the credential. The gateway does not store it.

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

- The provider of the credential chooses the host, and the key chooses the account. Each host says which provider's
  keys it takes, in `providerId`.
- For a paper account, make a `PaperApiKeyCredential` in place of an `ApiKeyCredential`. A paper API key starts with
  `plxp_`.
- A credential whose key or secret is missing cannot be made: the constructor throws, and names the part.
- Printing a credential leaves out its secret.

## Reading an error

A call that fails throws `ConnectError`. `errorDetail` reads the error the gateway put in it. The error has a code for
your program to act on, and a message for a person to read.

```typescript
import { ErrorCodes, errorDetail } from "@plurex/sdk";

try {
  await gateway.hosts.listMarkets({ hostId: "no-such-host" });
} catch (failed) {
  const error = errorDetail(failed);
  if (error?.code !== ErrorCodes.NOT_FOUND) throw failed;
  console.log(error.message);
}
```

- `errorDetail` returns `undefined` when the failure carries no error, for example when the gateway cannot be reached.
- `ErrorCodes` lists the codes. A later version of the API can add a code. When your program meets a code it does not
  know, act on the gRPC status of the failure, `ConnectError.from(failed).code`.
- The gateway refuses a request that breaks a rule of the API, with the gRPC status `Code.InvalidArgument` and the code
  `VALIDATION_FAILED`. `issues` lists each field at fault and what is wrong with it.

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
