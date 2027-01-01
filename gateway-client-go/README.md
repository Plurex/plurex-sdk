# Plurex

The Go client of the Plurex SDK.

Plurex is one trading API for many exchanges and brokers. You run the gateway on your own machine. Your program calls
the gateway over gRPC. This module has two parts. The first is the Go code generated from the API. The second is a thin
layer over that code. The thin layer does two things:

- it sends your credential with each call on an account;
- it reads the error that a failed call carries.

It needs Go 1.26 or later.

The documentation is at [docs.plurex.io](https://docs.plurex.io). Start with the
[gateway quickstart](https://docs.plurex.io/quickstart/gateway). The
[API reference](https://docs.plurex.io/api-reference/overview) has every call and type.

## Install

```
go get github.com/plurex/plurex-sdk/gateway-client-go
```

## A first call

Start a gateway first. The [Plurex SDK](https://github.com/Plurex/plurex-sdk#starting-a-gateway) explains how. Your
program connects to the gateway at `localhost:7070`.

A host is an exchange or a broker. It holds accounts and executes their orders. A venue is where a market trades. You
read market data from it. You do not need an API key to list the hosts of a gateway:

```go
package main

import (
	"context"
	"fmt"
	"log"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
)

func main() {
	conn, err := grpc.NewClient("localhost:7070", grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		log.Fatal(err)
	}
	defer conn.Close()

	gateway := plurex.NewGatewayClient(conn)
	hosts, err := gateway.Hosts.ListHosts(context.Background(), &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	for _, host := range hosts.GetItems() {
		fmt.Println(host.GetId())
	}
}
```

You make the connection and you close it. Make one connection and keep it. Every client that you make from it uses
the same connection.

`GatewayClient` gives you the services of the API:

| You use | For |
|---|---|
| `gateway.Hosts` | the hosts, and the markets of each |
| `gateway.Venues` | the venues, their markets and their market data |
| `gateway.Venue(id, credential)` | one venue: its markets and its market data. The credential is optional: give `nil` for none |
| `gateway.Account(credential)` | reading and trading one account |
| `gateway.PaperAccount(credential)` | adding and removing the funds of a paper account, and choosing its fees |
| `gateway.Assets` | the asset catalogue: which asset a host's name stands for, and what another host calls it |

The requests and responses are in the packages `execution/hosts/v1`, `execution/venues/v1`, `paper/v1` and `assets/v1`
of this module. The types that these share, such as `Instrument` and `ErrorDetail`, are in `common/v1`.

- A field that is optional, and holds text, a number or a bool, is a pointer. It is `nil` when it is not set.
  `proto.String` and `proto.Bool` make a pointer from a value.
- Every field has a method that reads it, such as `order.GetAveragePrice()`. It is safe to call on `nil`. It gives the
  zero value when the field is not set.
- A field that holds one of several variants has a type for each variant. Use a type switch to see which variant the
  field holds.
- Prices, sizes and amounts are strings. Read them with a decimal package such as
  [shopspring/decimal](https://pkg.go.dev/github.com/shopspring/decimal). A `float64` cannot hold every decimal exactly.
- To read a call that streams, use `Recv`. The stream closes when its context is cancelled.

## The credential

A credential has three parts: an API key, its secret, and the ID of the provider that the key is for, such as `bybit`. A
call on an account carries the credential of that account. You keep the credential. The gateway does not store it.

```go
credential, err := plurex.NewAPIKeyCredential(
	"bybit", os.Getenv("BYBIT_API_KEY"), os.Getenv("BYBIT_API_SECRET"))
if err != nil {
	log.Fatal(err)
}

account := gateway.Account(credential)
wallets, err := account.ListWallets(ctx, &hostsv1.ListWalletsRequest{})
if err != nil {
	log.Fatal(err)
}
for _, wallet := range wallets.GetItems() {
	fmt.Println(wallet.GetAsset(), wallet.GetAvailable())
}
```

- The provider of the credential chooses the host. The key chooses the account. Each host says in `ProviderId` which
  provider's keys it takes.
- For a paper account, use the paper host's provider, such as `bybit-paper`, and the paper account's API key, which
  starts with `plxp_`.
- You cannot make a credential when its key or secret is missing. The error names the missing part.
- When you print a credential, the secret is left out.

## Reading an error

`ErrorDetail` reads the error that the gateway put in a failed call. The error has a code and a message. Your
program acts on the code. A person reads the message.

```go
_, err := gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{
	HostId: "bybit",
	Instrument: &commonv1.Instrument{
		Base: "NOSUCHCOIN", Quote: "USDT", Type: &commonv1.Instrument_Spot_{Spot: &commonv1.Instrument_Spot{}},
	},
})
if refusal := plurex.ErrorDetail(err); refusal.GetCode() == plurex.CodeNotFound {
	fmt.Println(refusal.GetMessage())
} else if err != nil {
	log.Fatal(err)
}
```

- `ErrorDetail` returns `nil` when the failure carries no error. This happens, for example, when the gateway cannot be
  reached.
- The constants whose names start with `Code` are the codes. A later version of the API can add a code. When your
  program meets a code that it does not know, it should act on the gRPC status of the failure, `status.Code(err)`.
- The gateway refuses a request that breaks a rule of the API. It uses the gRPC status `codes.InvalidArgument` and the
  code `VALIDATION_FAILED`. The error's `Issues` list each field that is wrong, and what is wrong with it.
- When the code is `RATE_LIMITED`, `GetRetryAfter` says how long the host asks you to wait before you call it again. It
  is `nil` when the host does not say.
- When a venue refuses a stream, `GetInstruments` lists the instruments it was refused for.

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
