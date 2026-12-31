// First calls to a gateway: list its hosts and venues, and read the error of a call that fails.
//
// Start a gateway first. This example needs no API key, because listing hosts and venues needs none.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./first_calls
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package main

import (
	"cmp"
	"context"
	"fmt"
	"log"
	"os"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
	venuesv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/venues/v1"
)

func main() {
	ctx := context.Background()
	address := cmp.Or(os.Getenv("PLUREX_GATEWAY"), "localhost:7070")

	// The gateway runs on your own machine and does not use TLS there.
	conn, err := grpc.NewClient(address, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		log.Fatal(err)
	}
	defer conn.Close()
	gateway := plurex.NewGatewayClient(conn)

	// A host is an exchange or a broker that holds accounts and executes their orders.
	// A list comes in pages. A page that is not the last has a cursor. Ask again with that cursor for the next page,
	// until a page has none.
	fmt.Println("Hosts:")
	request := &hostsv1.ListHostsRequest{}
	for {
		page, err := gateway.Hosts.ListHosts(ctx, request)
		if err != nil {
			log.Fatal(err)
		}
		for _, host := range page.GetItems() {
			// A provider is the company or service an API key is held with.
			// The provider ID names the provider whose API keys work on this host.
			fmt.Printf("  %s (takes the API keys of %s)\n", host.GetId(), host.GetProviderId())
		}
		if page.GetNextCursor() == "" {
			break
		}
		request.Cursor = page.NextCursor
	}

	// A venue is where a market trades and its price forms. You read market data from it.
	fmt.Println("Venues:")
	venues, err := gateway.Venues.ListVenues(ctx, &venuesv1.ListVenuesRequest{})
	if err != nil {
		log.Fatal(err)
	}
	for _, venue := range venues.GetItems() {
		fmt.Printf("  %s\n", venue.GetId())
	}

	// The gateway puts an error in the failure of a call, with a code your program can act on and a message for a
	// person to read.
	_, err = gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{
		HostId: "bybit",
		Instrument: &commonv1.Instrument{
			Base: "NOSUCHCOIN", Quote: "USDT", Type: &commonv1.Instrument_Spot_{Spot: &commonv1.Instrument_Spot{}},
		},
	})
	refusal := plurex.ErrorDetail(err)
	if refusal == nil {
		// No error came with the failure, for example because the gateway is not running.
		log.Fatal(err)
	}
	fmt.Printf("Reading NOSUCHCOIN-USDT on bybit failed: %s: %s\n", refusal.GetCode(), refusal.GetMessage())
	if refusal.GetCode() == plurex.CodeNotFound {
		fmt.Println("The host has no such market.")
	}
}
