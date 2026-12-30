// The conventions of the contract, each on a real message: optional fields, enums, variants, decimals, times and
// paging.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper. It reads the account and
// places no order.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go get github.com/shopspring/decimal
//	go run ./conventions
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

	"github.com/shopspring/decimal"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"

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

	credential, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	account := gateway.Account(credential)
	btcSpot := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Spot_{Spot: &commonv1.Instrument_Spot{}},
	}
	// endregion

	closed, err := account.ListClosedOrders(ctx, &hostsv1.ListClosedOrdersRequest{
		Query: &hostsv1.ListClosedOrdersRequest_ByInstrument_{
			ByInstrument: &hostsv1.ListClosedOrdersRequest_ByInstrument{Instrument: btcSpot},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, order := range closed.GetItems() {
		// region optional
		if order.AveragePrice != nil { // an optional field is a pointer
			average, err := decimal.NewFromString(order.GetAveragePrice())
			if err != nil {
				log.Fatal(err)
			}
			fmt.Println(order.GetId(), "traded at", average)
		}
		// endregion

		// region enums
		switch order.GetState() {
		case hostsv1.OrderState_ORDER_STATE_FILLED:
			fmt.Println(order.GetId(), "is filled")
		case hostsv1.OrderState_ORDER_STATE_PENDING, hostsv1.OrderState_ORDER_STATE_LIVE:
			// still open
		default:
			fmt.Println(order.GetId(), "is closed, or in a state this client does not know")
		}
		// endregion
	}

	opened, leave := context.WithCancel(ctx)
	stream, err := account.SubscribeToOrders(opened, &hostsv1.SubscribeToOrdersRequest{})
	if err != nil {
		log.Fatal(err)
	}
	received, err := stream.Recv()
	if err != nil {
		log.Fatal(err)
	}
	orders := map[string]*hostsv1.Order{}
	// region variants
	switch message := received.GetMessage().(type) {
	case *hostsv1.SubscribeToOrdersResponse_Reset_:
		clear(orders)
		for _, order := range message.Reset_.GetOrders() {
			orders[order.GetId()] = order
		}
	case *hostsv1.SubscribeToOrdersResponse_Update:
		order := message.Update.GetOrder()
		orders[order.GetId()] = order
	default: // a variant this client does not know
	}
	// endregion
	leave() // the stream closes with its context
	check(received.GetReset_() != nil, "a stream of orders starts with a reset")

	// region request-variant
	request := &hostsv1.GetOrderRequest{
		Query: &hostsv1.GetOrderRequest_ByClientOrderId_{
			ByClientOrderId: &hostsv1.GetOrderRequest_ByClientOrderId{ClientOrderId: "my-order-1"},
		},
	}
	// endregion
	check(request.GetByClientOrderId().GetClientOrderId() == "my-order-1", "the request asks by client order ID")

	fills, err := account.ListFills(ctx, &hostsv1.ListFillsRequest{
		Query: &hostsv1.ListFillsRequest_ByInstrument_{
			ByInstrument: &hostsv1.ListFillsRequest_ByInstrument{Instrument: btcSpot},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, fill := range fills.GetItems() {
		// region decimals
		price, err := decimal.NewFromString(fill.GetPrice())
		if err != nil {
			log.Fatal(err)
		}
		size, err := decimal.NewFromString(fill.GetSize())
		if err != nil {
			log.Fatal(err)
		}
		notional := price.Mul(size)
		// endregion
		fmt.Println(fill.GetOrderId(), "traded", notional, "at", fill.GetExecutedAt().AsTime())
	}

	// region paging
	markets := &hostsv1.ListMarketsRequest{HostId: "bybit"}
	for {
		page, err := gateway.Hosts.ListMarkets(ctx, markets)
		if err != nil {
			log.Fatal(err)
		}
		for _, market := range page.GetItems() {
			fmt.Println(market.GetSymbol())
		}
		if page.GetNextCursor() == "" {
			break
		}
		markets.Cursor = page.NextCursor
	}
	// endregion
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
