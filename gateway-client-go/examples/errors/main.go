// Read the error of a call that fails: its gRPC status, its code and its issues.
//
// Start a gateway first. This example needs no API key. The request it makes breaks a rule of the contract, so the
// gateway refuses it.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./errors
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
	"google.golang.org/grpc/status"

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

	// region read-error
	lowercase := &commonv1.Instrument{
		Base: "btc", Quote: "USDT", Type: &commonv1.Instrument_Spot_{Spot: &commonv1.Instrument_Spot{}},
	}
	_, err = gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{HostId: "bybit", Instrument: lowercase})
	if err != nil {
		refusal := plurex.ErrorDetail(err)
		if refusal == nil {
			log.Fatal(err) // no ErrorDetail: the connection failed, or your own deadline passed
		}
		fmt.Println(status.Code(err), refusal.GetCode())
		for _, issue := range refusal.GetIssues() {
			fmt.Println(issue.GetPath(), "-", issue.GetMessage())
		}
	}
	// endregion

	refusal := plurex.ErrorDetail(err)
	check(refusal.GetCode() == "VALIDATION_FAILED", "the gateway refuses the instrument")
	check(len(refusal.GetIssues()) == 1 && refusal.GetIssues()[0].GetPath() == "instrument.base", "it names the field")
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
