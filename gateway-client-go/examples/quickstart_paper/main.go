// The paper quickstart: submit a paper order, read it back and cancel it.
//
// Put a paper account's API key in the environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the
// paper host bybit-paper and has funds.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go get github.com/shopspring/decimal
//	go run ./quickstart_paper
//
// It calls Plurex Cloud at app.plurex.io, and needs no gateway. To call a gateway that has the paper plugin instead,
// set PLUREX_GATEWAY to its address.

// region setup
package main

import (
	"cmp"
	"context"
	"fmt"
	"log"
	"os"

	"github.com/shopspring/decimal"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/protobuf/proto"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
)

// endregion

import "google.golang.org/grpc/credentials/insecure"

func connect() *grpc.ClientConn {
	// PLUREX_GATEWAY is set where the examples are checked, to call a gateway instead.
	if other := os.Getenv("PLUREX_GATEWAY"); other != "" {
		conn, err := grpc.NewClient(other, grpc.WithTransportCredentials(insecure.NewCredentials()))
		if err != nil {
			log.Fatal(err)
		}
		return conn
	}
	// region connect
	conn, err := grpc.NewClient(
		"app.plurex.io:443", grpc.WithTransportCredentials(credentials.NewClientTLSFromCert(nil, "")))
	if err != nil {
		log.Fatal(err)
	}
	// endregion
	return conn
}

// region setup
func main() {
	ctx := context.Background()
	// endregion
	conn := connect()
	// region connect
	defer conn.Close()
	client := plurex.NewGatewayClient(conn)

	hosts, err := client.Hosts.ListHosts(ctx, &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	for _, host := range hosts.GetItems() {
		fmt.Println(host.GetId(), "models", host.GetPaper().GetModelHostId(), "provider", host.GetProviderId())
	}
	// endregion

	// region rules
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}

	found, err := client.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{HostId: "bybit-paper", Instrument: btcPerp})
	if err != nil {
		log.Fatal(err)
	}
	market := found.GetMarket()
	limit := market.GetOrderTypes().GetLimit()

	fmt.Println("open", market.GetStatus().GetOpen() != nil)
	fmt.Println("tick", limit.GetPrice().GetIncrement())
	fmt.Println("size step", limit.GetSize().GetIncrement(), "min size", limit.GetSize().GetMin())
	// endregion
	check(market.GetStatus().GetOpen() != nil, "the market is open")

	// region submit
	credential, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	account := client.Account(credential)

	tick, err := decimal.NewFromString(limit.GetPrice().GetIncrement())
	if err != nil {
		log.Fatal(err)
	}
	price := decimal.NewFromInt(50000).Div(tick).Floor().Mul(tick)

	submitted, err := account.SubmitOrder(ctx, &hostsv1.SubmitOrderRequest{Order: &hostsv1.NewOrder{
		Instrument: btcPerp,
		Side:       commonv1.OrderSide_ORDER_SIDE_BUY,
		ReduceOnly: proto.Bool(false),
		Type: &hostsv1.NewOrder_Limit_{Limit: &hostsv1.NewOrder_Limit{
			Size:        cmp.Or(limit.GetSize().GetMin(), limit.GetSize().GetIncrement()),
			Price:       price.String(),
			TimeInForce: hostsv1.LimitOrderTif_LIMIT_ORDER_TIF_GTC,
			PostOnly:    proto.Bool(false),
		}},
	}})
	if err != nil {
		log.Fatal(err)
	}
	order := submitted.GetOrder()
	fmt.Println("submitted", order.GetId(), order.GetState())
	// endregion

	// region read-and-cancel
	byID := &hostsv1.GetOrderRequest{
		Query: &hostsv1.GetOrderRequest_ById_{ById: &hostsv1.GetOrderRequest_ById{OrderId: order.GetId()}},
	}
	read, err := account.GetOrder(ctx, byID)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println("read", read.GetOrder().GetId(), read.GetOrder().GetState())

	_, err = account.CancelOrder(ctx, &hostsv1.CancelOrderRequest{
		Command: &hostsv1.CancelOrderRequest_ById_{
			ById: &hostsv1.CancelOrderRequest_ById{OrderId: order.GetId()},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	// endregion

	check(read.GetOrder().GetId() == order.GetId(), "the order is read back")
	closed, err := account.GetOrder(ctx, byID)
	if err != nil {
		log.Fatal(err)
	}
	check(closed.GetOrder().GetState() == hostsv1.OrderState_ORDER_STATE_CANCELLED, "the order is cancelled")
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
