// The client's parts, one after another: a first call, a credential on a call, the error of a call that fails, and an
// order submitted to a paper account.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as
// BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The
// paper account is on the paper host bybit-paper. It submits one order to the paper account, and cancels it if the host
// accepts it.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./clients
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
	"google.golang.org/protobuf/proto"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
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

	// region first-call
	hosts, err := gateway.Hosts.ListHosts(ctx, &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	for _, host := range hosts.GetItems() {
		fmt.Println(host.GetId())
	}
	// endregion

	// region credential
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
	// endregion

	// region read-error
	_, err = gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{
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
	// endregion
	check(plurex.ErrorDetail(err).GetCode() == plurex.CodeNotFound, "the host has no such market")

	// region submit-order
	paper, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	paperAccount := gateway.Account(paper)

	submitted, err := paperAccount.SubmitOrder(ctx, &hostsv1.SubmitOrderRequest{Order: &hostsv1.NewOrder{
		Instrument: &commonv1.Instrument{
			Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
		},
		Side:       commonv1.OrderSide_ORDER_SIDE_BUY,
		ReduceOnly: proto.Bool(false),
		Type: &hostsv1.NewOrder_Limit_{Limit: &hostsv1.NewOrder_Limit{
			Size:        "0.001",
			Price:       "50000",
			TimeInForce: hostsv1.LimitOrderTif_LIMIT_ORDER_TIF_GTC,
			PostOnly:    proto.Bool(false),
		}},
	}})
	switch refusal := plurex.ErrorDetail(err); {
	case err == nil:
		fmt.Println(submitted.GetOrder().GetId(), submitted.GetOrder().GetState())
	case refusal.GetCode() == plurex.CodeValidationFailed:
		for _, issue := range refusal.GetIssues() {
			fmt.Printf("%s: %s\n", issue.GetPath(), issue.GetMessage())
		}
	case refusal.GetCode() == plurex.CodeInsufficientFunds:
		fmt.Println("the account cannot fund the order")
	default:
		fmt.Println("refused:", err)
	}
	// endregion

	if err == nil {
		_, err = paperAccount.CancelOrder(ctx, &hostsv1.CancelOrderRequest{
			Command: &hostsv1.CancelOrderRequest_ById_{
				ById: &hostsv1.CancelOrderRequest_ById{OrderId: submitted.GetOrder().GetId()},
			},
		})
		if err != nil {
			log.Fatal(err)
		}
	}
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
