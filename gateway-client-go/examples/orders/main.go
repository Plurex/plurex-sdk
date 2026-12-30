// Place, find and cancel orders, and recover when a submit has no clear outcome.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go get github.com/shopspring/decimal
//	go run ./orders
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
package main

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"log"
	"os"
	"slices"
	"time"

	"github.com/shopspring/decimal"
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

	// The credential names the provider and holds the key. It is all that says which account a call is for.
	credential, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	account := gateway.Account(credential)
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}
	// endregion

	// region rules
	found, err := gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{HostId: "bybit-paper", Instrument: btcPerp})
	if err != nil {
		log.Fatal(err)
	}
	market := found.GetMarket()
	rules := market.GetOrderTypes().GetLimit()
	if market.GetStatus().GetOpen() == nil || rules == nil {
		log.Fatal("the market takes no limit orders now")
	}

	tick, err := decimal.NewFromString(rules.GetPrice().GetIncrement())
	if err != nil {
		log.Fatal(err)
	}
	example := decimal.RequireFromString("58000.123")
	price := example.Div(tick).Floor().Mul(tick).String() // an example price, on the tick
	// The least size, where the host publishes one.
	size := cmp.Or(rules.GetSize().GetMin(), rules.GetSize().GetIncrement())
	postOnly := rules.GetOptions().GetSupportsPostOnly()
	takesGTC := slices.Contains(
		rules.GetOptions().GetSupportedTimeInForce(), hostsv1.LimitOrderTif_LIMIT_ORDER_TIF_GTC)
	// endregion
	check(takesGTC, "the market takes an order that rests")

	// region submit-limit
	submitted, err := account.SubmitOrder(ctx, &hostsv1.SubmitOrderRequest{Order: &hostsv1.NewOrder{
		Instrument:    btcPerp,
		Side:          commonv1.OrderSide_ORDER_SIDE_BUY,
		ReduceOnly:    proto.Bool(false),
		ClientOrderId: proto.String("grid-buy-0041"),
		Type: &hostsv1.NewOrder_Limit_{Limit: &hostsv1.NewOrder_Limit{
			Size:        size,
			Price:       price,
			TimeInForce: hostsv1.LimitOrderTif_LIMIT_ORDER_TIF_GTC,
			PostOnly:    proto.Bool(postOnly),
		}},
	}})
	if err != nil {
		log.Fatal(err)
	}
	order := submitted.GetOrder()
	fmt.Println(order.GetId(), order.GetState())
	// endregion

	// region market-by-notional
	buy250USDT := &hostsv1.NewOrder{
		Instrument: &commonv1.Instrument{
			Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Spot_{Spot: &commonv1.Instrument_Spot{}},
		},
		Side:       commonv1.OrderSide_ORDER_SIDE_BUY,
		ReduceOnly: proto.Bool(false),
		Type: &hostsv1.NewOrder_Market_{Market: &hostsv1.NewOrder_Market{
			Sizing:      &hostsv1.MarketSizing{Sizing: &hostsv1.MarketSizing_Notional{Notional: "250"}},
			TimeInForce: hostsv1.MarketOrderTif_MARKET_ORDER_TIF_IOC,
		}},
	}
	// endregion

	// region trigger-market
	stop := &hostsv1.NewOrder{
		Instrument:    btcPerp,
		Side:          commonv1.OrderSide_ORDER_SIDE_SELL,
		ReduceOnly:    proto.Bool(true),
		ClientOrderId: proto.String("stop-0042"),
		Type: &hostsv1.NewOrder_TriggerMarket_{TriggerMarket: &hostsv1.NewOrder_TriggerMarket{
			Sizing:      &hostsv1.MarketSizing{Sizing: &hostsv1.MarketSizing_Size{Size: "0.010"}},
			TimeInForce: hostsv1.MarketOrderTif_MARKET_ORDER_TIF_IOC,
			Trigger: &hostsv1.Trigger{
				Price:     "64900",
				Condition: hostsv1.TriggerCondition_TRIGGER_CONDITION_REF_PRICE_LTE.Enum(),
				Reference: hostsv1.TriggerReferencePrice_TRIGGER_REFERENCE_PRICE_MARK.Enum(),
			},
		}},
	}
	// endregion

	// region find
	read, err := account.GetOrder(ctx, &hostsv1.GetOrderRequest{
		Query: &hostsv1.GetOrderRequest_ByClientOrderId_{
			ByClientOrderId: &hostsv1.GetOrderRequest_ByClientOrderId{ClientOrderId: "grid-buy-0041"},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	// endregion
	check(read.GetOrder().GetId() == order.GetId(), "the order is found by its client order ID")

	// region open-orders
	open, err := account.ListOpenOrders(ctx, &hostsv1.ListOpenOrdersRequest{
		Query: &hostsv1.ListOpenOrdersRequest_ByInstrument_{
			ByInstrument: &hostsv1.ListOpenOrdersRequest_ByInstrument{Instrument: btcPerp},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, each := range open.GetItems() {
		fmt.Println(each.GetId(), each.GetState(), each.GetSizeTraded())
	}
	// endregion

	// region cancel
	_, err = account.CancelOrder(ctx, &hostsv1.CancelOrderRequest{
		Command: &hostsv1.CancelOrderRequest_ById_{
			ById: &hostsv1.CancelOrderRequest_ById{OrderId: order.GetId()},
		},
	})
	if err != nil {
		log.Fatal(err)
	}

	cancelled, err := account.CancelOrders(ctx, &hostsv1.CancelOrdersRequest{
		Command: &hostsv1.CancelOrdersRequest_ByClientOrderIds_{
			ByClientOrderIds: &hostsv1.CancelOrdersRequest_ByClientOrderIds{
				ClientOrderIds: []string{"grid-buy-0041", "grid-buy-0042"},
			},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, result := range cancelled.GetResults() {
		if failed := result.GetFailed(); failed != nil {
			fmt.Println(result.GetIdentifier(), failed.GetError().GetCode())
		}
	}

	_, err = account.CancelAllOrders(ctx, &hostsv1.CancelAllOrdersRequest{
		Command: &hostsv1.CancelAllOrdersRequest_ByInstrument_{
			ByInstrument: &hostsv1.CancelAllOrdersRequest_ByInstrument{Instrument: btcPerp},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	// endregion

	// The order types that are only built above are built as the contract has them.
	check(buy250USDT.GetMarket().GetSizing().GetNotional() == "250", "the order is sized by its notional")
	check(stop.GetTriggerMarket() != nil, "the stop is a trigger order")

	hosts, err := gateway.Hosts.ListHosts(ctx, &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	at := slices.IndexFunc(hosts.GetItems(), func(each *hostsv1.Host) bool { return each.GetId() == "bybit-paper" })
	placed, err := submit(ctx, account, hosts.GetItems()[at], &hostsv1.NewOrder{
		Instrument:    btcPerp,
		Side:          commonv1.OrderSide_ORDER_SIDE_BUY,
		ReduceOnly:    proto.Bool(false),
		ClientOrderId: proto.String("grid-buy-0043"),
		Type: &hostsv1.NewOrder_Limit_{Limit: &hostsv1.NewOrder_Limit{
			Size: size, Price: price, TimeInForce: hostsv1.LimitOrderTif_LIMIT_ORDER_TIF_GTC, PostOnly: proto.Bool(postOnly),
		}},
	})
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println("placed", placed.GetId())
	_, err = account.CancelOrder(ctx, &hostsv1.CancelOrderRequest{
		Command: &hostsv1.CancelOrderRequest_ById_{
			ById: &hostsv1.CancelOrderRequest_ById{OrderId: placed.GetId()},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
}

// region submit-and-reconcile

// errOutcomeUnknown says that the order may have been placed. Do not submit it again before you know.
var errOutcomeUnknown = errors.New("the order's outcome is not known")

// submit submits an order that has a client order ID, and answers with the order. A state of REJECTED with a size
// traded of zero means that it was not placed. Any error but errOutcomeUnknown means that it was refused.
func submit(
	ctx context.Context, account hostsv1.AccountServiceClient, host *hostsv1.Host, order *hostsv1.NewOrder,
) (*hostsv1.Order, error) {
	request, err := lookup(host, order)
	if err != nil {
		return nil, err
	}

	soon, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	submitted, err := account.SubmitOrder(soon, &hostsv1.SubmitOrderRequest{Order: order})
	switch status.Code(err) {
	case codes.OK:
		return submitted.GetOrder(), nil
	case codes.Unavailable, // UNAVAILABLE
		codes.DeadlineExceeded, // UPSTREAM_TIMEOUT, or your own deadline
		codes.Unknown,          // UPSTREAM_FAILURE
		codes.Internal,         // UNEXPECTED_ERROR
		codes.Canceled:         // the call was cut off before its answer
	default:
		return nil, err // refused: it was not placed
	}

	for look := range 5 {
		time.Sleep(time.Second << look)
		soon, cancel := context.WithTimeout(ctx, 10*time.Second)
		read, err := account.GetOrder(soon, request)
		cancel()
		if err == nil {
			return read.GetOrder(), nil
		}
		// Whatever the lookup failed with, it says nothing about the order. Look again.
		fmt.Println("lookup failed:", status.Code(err))
	}
	return nil, fmt.Errorf("%w: %s", errOutcomeUnknown, order.GetClientOrderId())
}

// lookup is the request this host takes to find an order by its client order ID.
func lookup(host *hostsv1.Host, order *hostsv1.NewOrder) (*hostsv1.GetOrderRequest, error) {
	can := host.GetCapabilities().GetGetOrder()
	switch {
	case can.GetSupportsByClientOrderId():
		return &hostsv1.GetOrderRequest{Query: &hostsv1.GetOrderRequest_ByClientOrderId_{
			ByClientOrderId: &hostsv1.GetOrderRequest_ByClientOrderId{ClientOrderId: order.GetClientOrderId()},
		}}, nil
	case can.GetSupportsByClientOrderIdForInstrument():
		return &hostsv1.GetOrderRequest{Query: &hostsv1.GetOrderRequest_ByClientOrderIdForInstrument_{
			ByClientOrderIdForInstrument: &hostsv1.GetOrderRequest_ByClientOrderIdForInstrument{
				Instrument: order.GetInstrument(), ClientOrderId: order.GetClientOrderId(),
			},
		}}, nil
	}
	return nil, errors.New("this host cannot find an order by its client order ID")
}

// endregion

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
