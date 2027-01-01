# Plurex

The Go client of the [Plurex SDK](https://github.com/Plurex/plurex-sdk): one trading API for many exchanges.

It needs Go 1.26 or later.

## Install

```
go get github.com/plurex/plurex-sdk/gateway-client-go
```

## A first call

First [start a gateway](https://github.com/Plurex/plurex-sdk#quick-start) on your own machine. Then list the
exchanges you can trade on. This needs no API key:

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

## Use an account

Give the gateway client your API key, its secret and the ID of the exchange:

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

The client sends the key with each call, and the gateway does not store it.

For a [paper account](https://docs.plurex.io/quickstart/paper), use the ID of a paper exchange, such as `bybit-paper`,
and the paper account's key.

## Learn more

- [Examples](https://github.com/Plurex/plurex-sdk/tree/main/gateway-client-go/examples)
- [Using a client](https://docs.plurex.io/gateway/clients): the services, credentials and errors
- [Guides](https://docs.plurex.io/guides/orders) to orders, accounts and market data
- [API reference](https://docs.plurex.io/api-reference/overview)

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
