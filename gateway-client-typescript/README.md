# Plurex

The TypeScript client of the Plurex SDK.

Plurex is one trading API for many exchanges and brokers. You run the gateway on your own machine. Your program calls
the gateway over gRPC. This package has two parts. The first is the TypeScript code generated from the API. The second
is a thin layer over that code. The thin layer does two things:

- it sends your credential with each call on an account;
- it reads the error that a failed call carries.

It needs Node.js 22.18 or later. It does not run in a browser.

The documentation is at [docs.plurex.io](https://docs.plurex.io). Start with the
[gateway quickstart](https://docs.plurex.io/quickstart/gateway). The
[API reference](https://docs.plurex.io/api-reference/overview) has every call and type.

## Install

```
npm install @plurex/sdk
```

The package is an ES module, so your program must be one too. Use `"type": "module"` in its `package.json`, or give the
file a name that ends in `.mts`.

## A first call

Start a gateway first. The [Plurex SDK](https://github.com/Plurex/plurex-sdk#starting-a-gateway) explains how. Your
program connects to the gateway at `localhost:7070`.

A host is an exchange or a broker. It holds accounts and executes their orders. A venue is where a market trades, and
you read market data from it. You do not need an API key to list the hosts of a gateway:

```typescript
import { createGrpcTransport, GatewayClient } from "@plurex/sdk";

const gateway = new GatewayClient(createGrpcTransport({ baseUrl: "http://localhost:7070" }));
for (const host of (await gateway.hosts.listHosts({})).items) {
  console.log(host.id);
}
```

Node.js can run a TypeScript file as it is: `node first-call.ts`.

The transport holds the connection. Make one transport and keep it. Each client that you make over it shares its
connection.

`GatewayClient` gives you the services of the API:

| You use | For |
|---|---|
| `gateway.hosts` | the hosts, and the markets of each |
| `gateway.venues` | the venues, their markets and their market data |
| `gateway.venue(id, credential)` | one venue: its markets and its market data. The credential is optional |
| `gateway.account(credential)` | reading and trading one account |
| `gateway.paperAccount(credential)` | adding and removing the funds of a paper account, and choosing its fees |
| `gateway.assets` | the asset catalogue: which asset a host's name stands for, and what another host calls it |

The types of the requests and responses, and the enums, are in `@plurex/sdk/execution/hosts/v1`,
`@plurex/sdk/execution/venues/v1`, `@plurex/sdk/paper/v1` and `@plurex/sdk/assets/v1`. The types that these share, such
as `Instrument` and `ErrorDetail`, are in `@plurex/sdk/common/v1`.

- You pass a plain object to a call. To make a message by itself, use `create` with the schema of the message, as in
  `create(InstrumentSchema, { base: "BTC", quote: "USDT", type: { case: "perp", value: {} } })`.
- An optional field is `undefined` when it is not set.
- A field that holds one of several variants has a `case` and a `value`. The `case` names the variant. After your
  program has checked the `case`, TypeScript knows the type of the `value`.
- Prices, sizes and amounts are strings. Read them with a decimal library such as
  [decimal.js](https://www.npmjs.com/package/decimal.js). A `number` cannot hold every decimal exactly.
- A time is a `Timestamp`. `timestampDate` makes a `Date` from it. `timestampFromDate` makes a `Timestamp` from a
  `Date`.
- You read a call that streams with `for await`. When you leave the loop, the stream closes.

## The credential

A credential has three parts: an API key, its secret, and the ID of the provider that the key is for, such as `bybit`. A
call on an account carries the credential of that account. You keep the credential. The gateway does not store it.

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

- The provider of the credential chooses the host. The key chooses the account. Each host says in `providerId` which
  provider's keys it takes.
- For a paper account, use the paper host's provider, such as `bybit-paper`, and the paper account's API key, which starts
  with `plxp_`.
- You cannot make a credential when its key or secret is missing. The constructor throws an error that names the missing
  part.
- When you print a credential, the secret is left out.

## Reading an error

A call that fails throws `ConnectError`. `errorDetail` reads the error that the gateway put in it. The error has a code
and a message. Your program acts on the code. A person reads the message.

```typescript
import { ErrorCodes, errorDetail } from "@plurex/sdk";

try {
  await gateway.hosts.getMarket({
    hostId: "bybit",
    instrument: { base: "NOSUCHCOIN", quote: "USDT", type: { case: "spot", value: {} } },
  });
} catch (failed) {
  const error = errorDetail(failed);
  if (error?.code !== ErrorCodes.NOT_FOUND) throw failed;
  console.log(error.message);
}
```

- `errorDetail` returns `undefined` when the failure carries no error. This happens, for example, when the gateway
  cannot be reached.
- `ErrorCodes` lists the codes. A later version of the API can add a code. When your program meets a code that it does
  not know, it should act on the gRPC status of the failure, `ConnectError.from(failed).code`.
- The gateway refuses a request that breaks a rule of the API. It uses the gRPC status `Code.InvalidArgument` and the
  code `VALIDATION_FAILED`. The error's `issues` list each field that is wrong, and what is
  wrong with it.
- When the code is `RATE_LIMITED`, `retryAfter` says how long the host asks you to wait before you call it again. It is
  `undefined` when the host does not say.
- When a venue refuses a stream, `instruments` lists the instruments it was refused for.

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
