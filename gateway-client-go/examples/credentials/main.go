// Build a credential for an exchange account and for a paper account, call an account with one, and choose what each
// venue is called with.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as
// BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. It
// reads the exchange account and places no order.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./credentials
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package main

// region setup
import (
	"cmp"
	"context"
	"log"
	"os"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
	venuesv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/venues/v1"
)

// endregion

func main() {
	// region setup
	ctx := context.Background()
	live, err := plurex.NewAPIKeyCredential(
		"bybit", os.Getenv("BYBIT_API_KEY"), os.Getenv("BYBIT_API_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	paper, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}

	address := cmp.Or(os.Getenv("PLUREX_GATEWAY"), "localhost:7070")
	conn, err := grpc.NewClient(address, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		log.Fatal(err)
	}
	defer conn.Close()
	gateway := plurex.NewGatewayClient(conn)

	// Every call on this account carries the credential.
	account := gateway.Account(live)
	wallets, err := account.ListWallets(ctx, &hostsv1.ListWalletsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	// endregion
	check(len(wallets.GetItems()) > 0, "the account has a wallet")
	onPaper, err := gateway.Account(paper).ListWallets(ctx, &hostsv1.ListWalletsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	check(len(onPaper.GetItems()) > 0, "the paper account has a wallet")

	// region venues
	keys := map[string]plurex.AccountCredential{"bybit": live} // your credentials, by provider

	venues, err := gateway.Venues.ListVenues(ctx, &venuesv1.ListVenuesRequest{})
	if err != nil {
		log.Fatal(err)
	}
	// For each venue you can read, what you make its reads and streams on.
	readable := map[string]venuesv1.VenueServiceClient{}
	for _, venue := range venues.GetItems() {
		takes := venue.GetCredential() // nil where the venue takes none
		if key, held := keys[takes.GetProviderId()]; held {
			readable[venue.GetId()] = gateway.VenuesWith(key)
		} else if !takes.GetRequired() {
			readable[venue.GetId()] = gateway.Venues
		}
		// else: a venue you hold no key for
	}
	// endregion

	// A venue that takes no credential ignores one that is sent.
	for _, venue := range []venuesv1.VenueServiceClient{readable["bybit"], gateway.VenuesWith(live)} {
		markets, err := venue.ListMarkets(ctx, &venuesv1.ListMarketsRequest{VenueId: "bybit"})
		if err != nil {
			log.Fatal(err)
		}
		check(len(markets.GetItems()) > 0, "the venue lists its markets")
	}
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
