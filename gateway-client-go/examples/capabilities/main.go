// Read what a host, its market and the market's venue declare, and branch on it.
//
// Start a gateway that has a host's plugin and its venue's first. This example needs no API key, because reading
// capabilities needs none.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./capabilities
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

	first, err := gateway.Hosts.ListHosts(ctx, &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	branch(first.GetItems()[0])

	// region market-and-venue
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}
	hosts, err := gateway.Hosts.ListHosts(ctx, &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	host := hosts.GetItems()[0]

	onHost, err := gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{
		HostId: host.GetId(), Instrument: btcPerp,
	})
	if err != nil {
		log.Fatal(err)
	}
	market := onHost.GetMarket()

	types := market.GetOrderTypes()
	postOnly := types.GetLimit().GetOptions().GetSupportsPostOnly()
	hasMarketOrders := types.GetMarket() != nil
	leverage := market.GetSettingSpecs().GetLeverage()
	canSetLeverage := host.GetCapabilities().GetSupportsSetMarketLeverage() &&
		leverage != nil && leverage.SetEffectScope != nil
	alwaysListsUntraded := market.GetUntradedClosedOrdersListed().GetAlways() != nil

	onVenue, err := gateway.Venues.GetMarket(ctx, &venuesv1.GetMarketRequest{
		VenueId: market.GetVenueId(), Instrument: btcPerp,
	})
	if err != nil {
		log.Fatal(err)
	}
	data := onVenue.GetMarket().GetData()

	topOfBook := data.GetOrderBookL1()
	hasTopOfBook := topOfBook != nil && topOfBook.SubscribeSource != nil // false where it has no stream
	madeByTheGateway := topOfBook.GetSubscribeSource() == venuesv1.DataSource_DATA_SOURCE_EMULATED
	mark := data.GetPrices().GetMark()
	hasMarkPrice := mark != nil && mark.GetSource != nil
	// endregion

	// What the gateway's first host, its BTC perpetual and that market's venue declare.
	check(findByClientOrderID(host, btcPerp, "grid-buy-0041").GetByClientOrderId() != nil, "the host finds the order")
	check(postOnly && hasMarketOrders && canSetLeverage && alwaysListsUntraded, "the market declares its rules")
	check(hasTopOfBook && !madeByTheGateway && hasMarkPrice, "the venue declares its data")
}

func branch(host *hostsv1.Host) {
	// region branch
	if host.GetId() == "bybit" {
		// never: this breaks on the next exchange
	}
	if host.GetCapabilities().GetGetOrder().GetSupportsByClientOrderId() {
		// read, then branch
	}
	// endregion
}

// region find-by-client-order-id

// findByClientOrderID is the request this host takes for a client order ID, or nil where it takes none.
func findByClientOrderID(
	host *hostsv1.Host, instrument *commonv1.Instrument, clientOrderID string,
) *hostsv1.GetOrderRequest {
	can := host.GetCapabilities().GetGetOrder()
	switch {
	case can.GetSupportsByClientOrderId():
		return &hostsv1.GetOrderRequest{Query: &hostsv1.GetOrderRequest_ByClientOrderId_{
			ByClientOrderId: &hostsv1.GetOrderRequest_ByClientOrderId{ClientOrderId: clientOrderID},
		}}
	case can.GetSupportsByClientOrderIdForInstrument():
		return &hostsv1.GetOrderRequest{Query: &hostsv1.GetOrderRequest_ByClientOrderIdForInstrument_{
			ByClientOrderIdForInstrument: &hostsv1.GetOrderRequest_ByClientOrderIdForInstrument{
				Instrument: instrument, ClientOrderId: clientOrderID,
			},
		}}
	}
	return nil
}

// endregion

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
