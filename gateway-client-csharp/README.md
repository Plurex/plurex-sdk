# Plurex

The C# client of the [Plurex SDK](https://github.com/Plurex/plurex-sdk): one trading API for many exchanges.

It needs .NET 10 or later.

## Install

```
dotnet add package Plurex
```

In a program that is a single file, run with `dotnet run`, put this line at its head instead:

```csharp
#:package Plurex@*
```

## A first call

First [start a gateway](https://github.com/Plurex/plurex-sdk#quick-start) on your own machine. Then list the
exchanges you can trade on. This needs no API key:

```csharp
using Grpc.Net.Client;
using Plurex;
using Plurex.Execution.Hosts.V1;

using var channel = GrpcChannel.ForAddress("http://localhost:7070");
var gateway = new GatewayClient(channel);
foreach (var host in (await gateway.Hosts.ListHostsAsync(new ListHostsRequest())).Items)
    Console.WriteLine(host.Id);
```

## Use an account

Give the gateway client your API key, its secret and the ID of the exchange:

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

The client sends the key with each call, and the gateway does not store it.

For a [paper account](https://docs.plurex.io/quickstart/paper), use the ID of a paper exchange, such as `bybit-paper`,
and the paper account's key.

## Learn more

- [Examples](https://github.com/Plurex/plurex-sdk/tree/main/gateway-client-csharp/examples)
- [Using a client](https://docs.plurex.io/gateway/clients): the services, credentials and errors
- [Guides](https://docs.plurex.io/guides/orders) to orders, accounts and market data
- [API reference](https://docs.plurex.io/api-reference/overview)

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
