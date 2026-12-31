// Follow an account's orders and the postings to its balances on its two streams, reconciling with a read when a stream
// opens. It runs until it is stopped.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds. The program
// places one small market order, so that both streams have something to report.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./account_streams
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
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"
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

	// The credential names the provider and holds the key. The key decides which account a call is for. You give it to a
	// stream once, when you open the stream.
	credential, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	account := gateway.Account(credential)
	// endregion

	ended := make(chan error)
	go func() { ended <- followOrders(ctx, account) }()
	go func() { ended <- followTransactions(ctx, account) }()
	trade(ctx, account)
	log.Fatal(<-ended)
}

// region orders

// followOrders keeps the account's open orders, and opens the stream again each time it ends.
func followOrders(ctx context.Context, account hostsv1.AccountServiceClient) error {
	open := map[string]*hostsv1.Order{}
	toRead := map[string]bool{} // the IDs of orders that closed while no stream was open
	for {
		err := followOneStream(ctx, account, open, toRead)
		switch status.Code(err) {
		case codes.Unauthenticated, codes.PermissionDenied, codes.Unimplemented, codes.NotFound:
			return err // opening the stream again does not help
		}
		time.Sleep(time.Second)
	}
}

func followOneStream(
	ctx context.Context, account hostsv1.AccountServiceClient, open map[string]*hostsv1.Order, toRead map[string]bool,
) error {
	stream, err := account.SubscribeToOrders(ctx, &hostsv1.SubscribeToOrdersRequest{})
	if err != nil {
		return err
	}
	for {
		message, err := stream.Recv()
		if err != nil {
			return err
		}
		if reset := message.GetReset_(); reset != nil {
			for id := range open {
				toRead[id] = true
			}
			clear(open)
			for _, order := range reset.GetOrders() {
				open[order.GetId()] = order
				delete(toRead, order.GetId())
			}
			for id := range toRead {
				readClosed(ctx, account, id, toRead)
			}
		}
		if update := message.GetUpdate(); update != nil {
			order := update.GetOrder()
			switch order.GetState() {
			case hostsv1.OrderState_ORDER_STATE_PENDING, hostsv1.OrderState_ORDER_STATE_LIVE:
				open[order.GetId()] = order
			default:
				delete(open, order.GetId())
			}
			fmt.Println(order.GetId(), order.GetState(), update.GetChange())
		}
	}
}

func readClosed(ctx context.Context, account hostsv1.AccountServiceClient, id string, toRead map[string]bool) {
	read, err := account.GetOrder(ctx, &hostsv1.GetOrderRequest{
		Query: &hostsv1.GetOrderRequest_ById_{ById: &hostsv1.GetOrderRequest_ById{OrderId: id}},
	})
	if err != nil {
		// The other orders are still followed. This one is read again at the next reset, unless the host does not have
		// it.
		fmt.Println("could not read", id, status.Code(err))
		if status.Code(err) == codes.NotFound {
			delete(toRead, id)
		}
		return
	}
	delete(toRead, id)
	fmt.Println("while away", id, read.GetOrder().GetState())
}

// endregion

// region transactions
func followTransactions(ctx context.Context, account hostsv1.AccountServiceClient) error {
	seen := map[string]bool{} // the IDs of the postings applied
	apply := func(posting *hostsv1.Transaction) {
		if !seen[posting.GetId()] {
			seen[posting.GetId()] = true
			fmt.Println(posting.GetId(), posting.GetAmount().GetValue(), posting.GetAmount().GetAsset())
		}
	}

	stream, err := account.SubscribeToTransactions(ctx, &hostsv1.SubscribeToTransactionsRequest{})
	if err != nil {
		return err
	}
	for {
		message, err := stream.Recv()
		if err != nil {
			return err
		}
		if message.GetOpened() != nil {
			request := &hostsv1.ListTransactionsRequest{}
			for {
				page, err := account.ListTransactions(ctx, request)
				if err != nil {
					return err
				}
				for _, posting := range page.GetItems() {
					apply(posting)
				}
				if page.GetNextCursor() == "" {
					break
				}
				request.Cursor = page.NextCursor
			}
		}
		if posting := message.GetTransaction(); posting != nil {
			apply(posting)
		}
	}
}

// endregion

// trade buys a small amount at once. The order is reported on one stream, and its fee on the other.
func trade(ctx context.Context, account hostsv1.AccountServiceClient) {
	time.Sleep(2 * time.Second) // both streams have had time to open
	_, err := account.SubmitOrder(ctx, &hostsv1.SubmitOrderRequest{Order: &hostsv1.NewOrder{
		Instrument: &commonv1.Instrument{
			Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
		},
		Side:       commonv1.OrderSide_ORDER_SIDE_BUY,
		ReduceOnly: proto.Bool(false),
		Type: &hostsv1.NewOrder_Market_{Market: &hostsv1.NewOrder_Market{
			Sizing:      &hostsv1.MarketSizing{Sizing: &hostsv1.MarketSizing_Size{Size: "2"}},
			TimeInForce: hostsv1.MarketOrderTif_MARKET_ORDER_TIF_IOC,
		}},
	}})
	if err != nil {
		log.Fatal(err)
	}
}
