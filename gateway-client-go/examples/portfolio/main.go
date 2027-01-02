// Read an account: its balances, positions, margin and history, and set its leverage and position mode in one market.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds. The program
// buys a little of one market and sells it again, so that the account has something to read.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go get github.com/shopspring/decimal
//	go run ./portfolio
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
package main

import (
	"cmp"
	"context"
	"fmt"
	"iter"
	"log"
	"os"
	"slices"
	"time"

	"github.com/shopspring/decimal"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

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

	// The credential names the provider and holds the key. The key decides which account a call is for.
	credential, err := plurex.NewAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	account := gateway.Account(credential)
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}
	// endregion

	// A position to read.
	bought := marketOrder(ctx, account, btcPerp, commonv1.OrderSide_ORDER_SIDE_BUY, false)

	assets := map[string]bool{}
	// region wallets
	wallets := pages(func(cursor *string) (*hostsv1.ListWalletsResponse, error) {
		return account.ListWallets(ctx, &hostsv1.ListWalletsRequest{Cursor: cursor})
	})
	for wallet, err := range wallets {
		if err != nil {
			log.Fatal(err)
		}
		fmt.Println(wallet.GetId(), wallet.GetAsset(), wallet.GetTotal(), wallet.GetAvailable())
		// endregion
		assets[wallet.GetAsset()] = true
		// region wallets
	}
	// endregion
	check(assets["USDT"], "the account has USDT")

	var held []string
	// region positions
	positions := pages(func(cursor *string) (*hostsv1.ListOpenPositionsResponse, error) {
		return account.ListOpenPositions(ctx, &hostsv1.ListOpenPositionsRequest{Cursor: cursor})
	})
	for position, err := range positions {
		if err != nil {
			log.Fatal(err)
		}
		instrument := position.GetInstrument()
		if long := position.GetLongSide(); long != nil {
			fmt.Println(instrument.GetBase(), instrument.GetQuote(), "long", long.GetSize())
		}
		if short := position.GetShortSide(); short != nil {
			fmt.Println(instrument.GetBase(), instrument.GetQuote(), "short", short.GetSize())
		}
		// endregion
		held = append(held, position.GetLongSide().GetSize())
		// region positions
	}
	// endregion
	check(slices.Equal(held, []string{"2"}), "the account has one position")

	// region margin
	groups := pages(func(cursor *string) (*hostsv1.ListMarginStatesResponse, error) {
		return account.ListMarginStates(ctx, &hostsv1.ListMarginStatesRequest{Cursor: cursor})
	})
	for group, err := range groups {
		if err != nil {
			log.Fatal(err)
		}
		fmt.Println(group.GetMarginGroupId(), group.GetCollateralValue(), group.GetInitialMargin(), group.GetValueAsset())
		if group.MaintenanceMarginUsage != nil {
			fmt.Println("  maintenance margin usage", group.GetMaintenanceMarginUsage())
		}
	}
	// endregion

	// region market-state
	read, err := account.GetMarketState(ctx, &hostsv1.GetMarketStateRequest{Instrument: btcPerp})
	if err != nil {
		log.Fatal(err)
	}
	switch state := read.GetState().GetState().(type) {
	case *hostsv1.MarketState_Derivative_:
		collateral := state.Derivative.GetCollateral()
		fmt.Println("can open with", collateral.GetAvailable(), collateral.GetValueAsset())
	case *hostsv1.MarketState_Spot_:
		base, quote := state.Spot.GetBase(), state.Spot.GetQuote()
		fmt.Println("holds", base.GetAvailable(), "base and", quote.GetAvailable(), "quote")
	}
	// endregion
	check(read.GetState().GetDerivative().GetPosition().GetLongSide().GetSize() == "2", "the market has the position")

	// Close the position first, because a host can refuse to change a market's settings while one is open.
	sold := marketOrder(ctx, account, btcPerp, commonv1.OrderSide_ORDER_SIDE_SELL, true)

	// region leverage-and-position-mode
	set, err := account.SetMarketLeverage(ctx, &hostsv1.SetMarketLeverageRequest{Instrument: btcPerp, Leverage: "5"})
	if err != nil {
		log.Fatal(err)
	}
	if leverage := set.GetLeverageSetting().GetEnabled(); leverage != nil {
		fmt.Println("leverage", leverage.GetLeverage())
	}

	mode, err := account.SetMarketPositionMode(ctx, &hostsv1.SetMarketPositionModeRequest{
		Instrument: btcPerp, Mode: hostsv1.PositionMode_POSITION_MODE_NETTING,
	})
	if err != nil {
		log.Fatal(err)
	}
	// endregion
	check(set.GetLeverageSetting().GetEnabled().GetLeverage() == "5", "the leverage is set")
	check(mode.GetMode() == hostsv1.PositionMode_POSITION_MODE_NETTING, "the position mode is set")

	// region closed-orders
	since := &hostsv1.ListClosedOrdersRequest_ByInstrumentAfter_{
		ByInstrumentAfter: &hostsv1.ListClosedOrdersRequest_ByInstrumentAfter{
			Instrument: btcPerp, After: timestamppb.New(time.Now().Add(-65 * time.Minute)),
		},
	}
	orders := pages(func(cursor *string) (*hostsv1.ListClosedOrdersResponse, error) {
		return account.ListClosedOrders(ctx, &hostsv1.ListClosedOrdersRequest{Query: since, Cursor: cursor})
	})
	closed := map[string]*hostsv1.Order{}
	for order, err := range orders {
		if err != nil {
			log.Fatal(err)
		}
		closed[order.GetId()] = order
	}
	// endregion
	check(len(closed) == 2 && closed[bought.GetId()] != nil && closed[sold.GetId()] != nil, "both orders are closed")

	// region fills
	ofOrder := &hostsv1.ListFillsRequest_ByOrderId_{
		ByOrderId: &hostsv1.ListFillsRequest_ByOrderId{OrderId: "1234"},
	}
	fills := pages(func(cursor *string) (*hostsv1.ListFillsResponse, error) {
		return account.ListFills(ctx, &hostsv1.ListFillsRequest{Query: ofOrder, Cursor: cursor})
	})
	for fill, err := range fills {
		if err != nil {
			log.Fatal(err)
		}
		fmt.Println(fill.GetPrice(), fill.GetSize(), fill.GetFees())
	}
	// endregion

	// region every-fill
	everyFill := &hostsv1.ListFillsRequest_Global_{Global: &hostsv1.ListFillsRequest_Global{}}
	// endregion
	filled := map[string]bool{}
	for fill, err := range pages(func(cursor *string) (*hostsv1.ListFillsResponse, error) {
		return account.ListFills(ctx, &hostsv1.ListFillsRequest{Query: everyFill, Cursor: cursor})
	}) {
		if err != nil {
			log.Fatal(err)
		}
		filled[fill.GetOrderId()] = true
	}
	check(filled[bought.GetId()] && filled[sold.GetId()], "both orders have fills")

	// region transactions
	postings := pages(func(cursor *string) (*hostsv1.ListTransactionsResponse, error) {
		return account.ListTransactions(ctx, &hostsv1.ListTransactionsRequest{Cursor: cursor})
	})
	fees := map[string]decimal.Decimal{}
	for posting, err := range postings {
		if err != nil {
			log.Fatal(err)
		}
		if posting.GetType() == hostsv1.TransactionType_TRANSACTION_TYPE_TRADING_FEE {
			value, err := decimal.NewFromString(posting.GetAmount().GetValue())
			if err != nil {
				log.Fatal(err)
			}
			asset := posting.GetAmount().GetAsset()
			fees[asset] = fees[asset].Add(value)
		}
	}
	// endregion
	check(fees["USDT"].IsNegative(), "the account paid fees")
	fmt.Println("fees", fees["USDT"])
}

// region paging

// page is one page of a listing of T.
type page[T any] interface {
	GetItems() []T
	GetNextCursor() string
}

// pages is every item of a paged listing. A page that cannot be read ends it with an error.
func pages[T any, PAGE page[T]](call func(cursor *string) (PAGE, error)) iter.Seq2[T, error] {
	return func(yield func(T, error) bool) {
		var cursor *string
		for {
			read, err := call(cursor)
			if err != nil {
				var none T
				yield(none, err)
				return
			}
			for _, item := range read.GetItems() {
				if !yield(item, nil) {
					return
				}
			}
			next := read.GetNextCursor()
			if next == "" {
				return
			}
			cursor = &next
		}
	}
}

// endregion

// marketOrder trades two contracts of the market at once, and returns the order.
func marketOrder(
	ctx context.Context, account hostsv1.AccountServiceClient,
	instrument *commonv1.Instrument, side commonv1.OrderSide, reduceOnly bool,
) *hostsv1.Order {
	submitted, err := account.SubmitOrder(ctx, &hostsv1.SubmitOrderRequest{Order: &hostsv1.NewOrder{
		Instrument: instrument,
		Side:       side,
		ReduceOnly: proto.Bool(reduceOnly),
		Type: &hostsv1.NewOrder_Market_{Market: &hostsv1.NewOrder_Market{
			Sizing:      &hostsv1.MarketSizing{Sizing: &hostsv1.MarketSizing_Size{Size: "2"}},
			TimeInForce: hostsv1.MarketOrderTif_MARKET_ORDER_TIF_IOC,
		}},
	}})
	if err != nil {
		log.Fatal(err)
	}
	return submitted.GetOrder()
}

// check stops the program if a condition is false.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("check failed: ", what)
	}
}
