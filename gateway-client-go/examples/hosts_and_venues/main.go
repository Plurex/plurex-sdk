// Find the venue a host's market trades on, and read both statuses.
//
// Start a gateway that has a host's plugin and its venue's first. This example needs no API key, because reading hosts,
// venues and their markets needs none.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./hosts_and_venues
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
package main

import (
	"cmp"
	"context"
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

import "google.golang.org/protobuf/proto"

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

	// region venue-of-market
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}

	// The host's market: how it is traded, and the venue it trades on.
	onHost, err := gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{HostId: "bybit", Instrument: btcPerp})
	if err != nil {
		log.Fatal(err)
	}
	hostMarket := onHost.GetMarket()

	// The same instrument on that venue, which is where you read its market data.
	onVenue, err := gateway.Venues.GetMarket(ctx, &venuesv1.GetMarketRequest{
		VenueId: hostMarket.GetVenueId(), Instrument: btcPerp,
	})
	if err != nil {
		log.Fatal(err)
	}
	venueMarket := onVenue.GetMarket()
	// endregion
	check(proto.Equal(venueMarket.GetInstrument(), hostMarket.GetInstrument()), "the instrument is the same")

	// region statuses
	takesOrders := hostMarket.GetStatus().GetOpen() != nil
	isTrading := venueMarket.GetStatus().GetTrading() != nil
	// endregion
	check(takesOrders && isTrading, "the market is open")
}

// check stops the program if a condition is false.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("check failed: ", what)
	}
}
