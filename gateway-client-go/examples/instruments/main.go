// Build instruments, find a host's markets by instrument, and read what a size means.
//
// Start a gateway first. This example needs no API key, because reading a host's markets needs none.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./instruments
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package main

// region setup
import (
	"cmp"
	"context"
	"fmt"
	"log"
	"os"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/protobuf/proto"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
)

// endregion

func main() {
	// region setup
	ctx := context.Background()
	address := cmp.Or(os.Getenv("PLUREX_GATEWAY"), "localhost:7070")
	conn, err := grpc.NewClient(address, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		log.Fatal(err)
	}
	defer conn.Close()
	gateway := plurex.NewGatewayClient(conn)
	// endregion

	// region build
	const expiry = "2027-03-26"

	spot := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Spot_{Spot: &commonv1.Instrument_Spot{}},
	}
	perp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}
	inversePerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USD", Type: &commonv1.Instrument_PerpInv_{PerpInv: &commonv1.Instrument_PerpInv{}},
	}
	future := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT",
		Type: &commonv1.Instrument_Future_{Future: &commonv1.Instrument_Future{Expiry: expiry}},
	}
	inverseFuture := &commonv1.Instrument{
		Base: "BTC", Quote: "USD",
		Type: &commonv1.Instrument_FutureInv_{FutureInv: &commonv1.Instrument_FutureInv{Expiry: expiry}},
	}
	// endregion
	check(spot.GetSpot() != nil && inversePerp.GetPerpInv() != nil, "each instrument has its type")
	check(future.GetFuture() != nil && inverseFuture.GetFutureInv() != nil, "each future has its type")

	// region type
	_, isPerp := perp.GetType().(*commonv1.Instrument_Perp_)
	// endregion
	check(isPerp, "the instrument is a perpetual")

	// region find
	page, err := gateway.Hosts.ListMarkets(ctx, &hostsv1.ListMarketsRequest{
		HostId: "bybit",
		Quote:  proto.String("USDT"),
		Types:  []commonv1.InstrumentType{commonv1.InstrumentType_INSTRUMENT_TYPE_PERP},
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, market := range page.GetItems() {
		fmt.Println(market.GetInstrument().GetBase(), market.GetInstrument().GetQuote(), market.GetSymbol())
	}
	// endregion
	check(len(page.GetItems()) == 1 && proto.Equal(page.GetItems()[0].GetInstrument(), perp), "one market is found")

	// region contract-details
	found, err := gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{HostId: "bybit", Instrument: inversePerp})
	if err != nil {
		log.Fatal(err)
	}
	details := found.GetMarket().GetContractDetails()
	fmt.Println(details.GetContractType(), details.GetContractSize(), details.GetContractSizeAsset(),
		"settles in", details.GetSettlementAsset())
	// endregion
	check(details.GetContractType() == commonv1.ContractType_CONTRACT_TYPE_INVERSE, "the contract is inverse")
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
