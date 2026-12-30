// The gateway quickstart: list a gateway's hosts and venues, read an order book with no key, then call an exchange
// account and a paper account.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as
// BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The
// paper account is on the paper host bybit-paper.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./quickstart_gateway
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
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

// endregion

// region setup
func main() {
	ctx := context.Background()
	address := cmp.Or(os.Getenv("PLUREX_GATEWAY"), "localhost:7070")
	conn, err := grpc.NewClient(address, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		log.Fatal(err)
	}
	defer conn.Close()
	gateway := plurex.NewGatewayClient(conn)
	// endregion

	// region list
	hosts, err := gateway.Hosts.ListHosts(ctx, &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	for _, host := range hosts.GetItems() {
		fmt.Println("host", host.GetId(), "provider", host.GetProviderId(), "venues", host.GetVenueIds())
	}

	venues, err := gateway.Venues.ListVenues(ctx, &venuesv1.ListVenuesRequest{})
	if err != nil {
		log.Fatal(err)
	}
	for _, venue := range venues.GetItems() {
		fmt.Println("venue", venue.GetId(), "takes a credential:", venue.GetCredential() != nil)
	}
	// endregion

	// region order-book
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}

	read, err := gateway.Venues.GetOrderBookL2(ctx, &venuesv1.GetOrderBookL2Request{
		VenueId: "bybit", Instrument: btcPerp,
	})
	if err != nil {
		log.Fatal(err)
	}
	bids, asks := read.GetOrderBook().GetBids(), read.GetOrderBook().GetAsks()
	if len(bids) > 0 && len(asks) > 0 {
		fmt.Println("best bid", bids[0].GetPrice(), "best ask", asks[0].GetPrice())
	}
	// endregion

	// region account
	bybit, err := plurex.NewAPIKeyCredential(
		"bybit", os.Getenv("BYBIT_API_KEY"), os.Getenv("BYBIT_API_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	account := gateway.Account(bybit)

	wallets, err := account.ListWallets(ctx, &hostsv1.ListWalletsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	for _, wallet := range wallets.GetItems() {
		fmt.Println(wallet.GetAsset(), wallet.GetTotal(), wallet.GetAvailable())
	}
	// endregion

	// region paper
	paper, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	onPaper, err := gateway.Account(paper).ListWallets(ctx, &hostsv1.ListWalletsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println("the paper account has", len(onPaper.GetItems()), "wallet(s)")
	// endregion
	check(len(onPaper.GetItems()) > 0, "the paper account has a wallet")
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
