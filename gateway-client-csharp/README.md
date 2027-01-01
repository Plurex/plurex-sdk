# Plurex

The C# client of the Plurex SDK.

Plurex is one trading API for many exchanges and brokers. You run the gateway on your own machine, and your program
calls it over gRPC. This package holds the C# code generated from the API, and a thin layer over it that does two
things:

- it sends your credential with each call on an account;
- it reads the error that a failed call carries.

It needs .NET 10 or later.

The documentation is at [docs.plurex.io](https://docs.plurex.io). Start with the
[gateway quickstart](https://docs.plurex.io/quickstart/gateway). The
[API reference](https://docs.plurex.io/api-reference/overview) has every call and type.

## Install

```
dotnet add package Plurex
```

In a program that is a single file, run with `dotnet run`, put this line at its head instead:

```csharp
#:package Plurex@*
```

## A first call

Start a gateway first. The [Plurex SDK](https://github.com/Plurex/plurex-sdk#starting-a-gateway) explains how. Your
program connects to the gateway at `localhost:7070`.

A host is an exchange or a broker that holds accounts and executes their orders. You do not need an API key to list the
hosts of a gateway:

```csharp
using Grpc.Net.Client;
using Plurex;
using Plurex.Execution.Hosts.V1;

using var channel = GrpcChannel.ForAddress("http://localhost:7070");
var gateway = new GatewayClient(channel);
foreach (var host in (await gateway.Hosts.ListHostsAsync(new ListHostsRequest())).Items)
    Console.WriteLine(host.Id);
```

You make the channel and you dispose of it. Make one channel and keep it. Each client that you make over it shares its
connection.

`GatewayClient` gives you the services of the API:

| You use | For |
|---|---|
| `gateway.Hosts` | the hosts, and the markets of each |
| `gateway.Venues` | the venues, their markets and their market data |
| `gateway.Venue(id, credential)` | one venue: its markets and its market data. The credential is optional |
| `gateway.Account(credential)` | reading and trading one account |
| `gateway.PaperAccount(credential)` | adding and removing the funds of a paper account, and choosing its fees |
| `gateway.Assets` | the asset catalogue: which asset a host's name stands for, and what another host calls it |

The requests and responses are in `Plurex.Execution.Hosts.V1`, `Plurex.Execution.Venues.V1`, `Plurex.Paper.V1` and
`Plurex.Assets.V1`. What they share, such as `Instrument` and `ErrorDetail`, is in `Plurex.Common.V1`.

- An optional field that holds text or a number has a property that says whether it is set, such as
  `order.HasAveragePrice`. An optional field that holds a message is `null` when it is not set.
- Prices, sizes and amounts are text. Read them with
  `decimal.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture)`: on some machines `decimal.Parse` expects a
  comma, and a small amount can be written as `1e-8`. Write them with `CultureInfo.InvariantCulture`.

## The credential

A credential is an API key, its secret, and the ID of the provider that the key is for, such as `bybit`. A call on an
account carries the credential of that account. You keep the credential. The gateway does not store it.

```csharp
var credential = new ApiKeyCredential(
    "bybit",
    Environment.GetEnvironmentVariable("BYBIT_API_KEY")!,
    Environment.GetEnvironmentVariable("BYBIT_API_SECRET")!
);

var account = gateway.Account(credential);
foreach (var wallet in (await account.ListWalletsAsync(new ListWalletsRequest())).Items)
    Console.WriteLine($"{wallet.Asset} {wallet.Available}");
```

- The provider of the credential chooses the host, and the key chooses the account. Each host says which provider's
  keys it takes, in `ProviderId`.
- For a paper account, use the paper host's provider, such as `bybit-paper`, and the paper account's API key, which
  starts with `plxp_`.
- When you print a credential, the secret is left out.

## Reading an error

A call that fails throws `RpcException`. `GetErrorDetail` reads the error the gateway put in it. The error has a code
for your program to act on, and a message for a person to read.

```csharp
using Grpc.Core;
using Plurex.Common.V1;

try
{
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest
        {
            HostId = "bybit",
            Instrument = new Instrument
            {
                Base = "NOSUCHCOIN",
                Quote = "USDT",
                Spot = new Instrument.Types.Spot(),
            },
        }
    );
}
catch (RpcException failed) when (failed.GetErrorDetail()?.Code == ErrorCodes.NotFound)
{
    Console.WriteLine(failed.GetErrorDetail()!.Message);
}
```

- `GetErrorDetail` returns `null` when the failure carries no error, for example when the gateway cannot be reached.
- `ErrorCodes` lists the codes. A later version of the API can add a code. If your program gets a code it does not
  know, act on the gRPC status of the failure, `failed.StatusCode`.
- The gateway refuses a request that breaks a rule of the API, with the gRPC status `InvalidArgument` and the code
  `VALIDATION_FAILED`. `Issues` lists each field that is wrong, and why.
- When the code is `RATE_LIMITED`, `RetryAfter` says how long the host asks you to wait before you call it again. It is
  `null` when the host does not say.
- When a venue refuses a stream, `Instruments` lists the instruments it was refused for.

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
