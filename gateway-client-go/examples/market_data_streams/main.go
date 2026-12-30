// Follow a venue's trades and candles, then keep an order book from its stream.
//
// It runs until it is stopped: it keeps the book for as long as it is left to, and opens the stream again when it ends.
//
// Start a gateway that has a venue's plugin first. This example needs no API key, because the venue bybit takes none.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go get github.com/shopspring/decimal
//	go run ./market_data_streams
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

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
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
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}
	instruments := []*commonv1.Instrument{btcPerp}
	// endregion

	// The page shows the order book first. It is last here, because it never ends: each of the two streams before it is
	// left once it has had an update.
	trades(ctx, gateway, instruments)
	candles(ctx, gateway, instruments)

	at := &venuesv1.GetOrderBookL2Request{VenueId: "bybit", Instrument: btcPerp}
	read, err := gateway.Venues.GetOrderBookL2(ctx, at)
	if err != nil {
		log.Fatal(err)
	}
	orderBook := read.GetOrderBook()
	// region behind
	behind := time.Since(orderBook.GetReceivedAt().AsTime()) // by your clock
	// endregion
	check(behind.Abs() < time.Minute, "the book is not old")

	// region order-book
	for {
		err := followBook(ctx, gateway, instruments)
		switch status.Code(err) {
		case codes.InvalidArgument, codes.Unimplemented, codes.Unauthenticated, codes.NotFound:
			log.Fatal(err) // opening the stream again does not change this
		}
		time.Sleep(time.Second) // then open another, which starts with a reset
	}
	// endregion
}

func trades(ctx context.Context, gateway *plurex.GatewayClient, instruments []*commonv1.Instrument) {
	ctx, leave := context.WithCancel(ctx)
	defer leave()

	// region trades
	stream, err := gateway.Venues.SubscribeToTrades(ctx, &venuesv1.SubscribeToTradesRequest{
		VenueId: "bybit", Instruments: instruments,
	})
	if err != nil {
		log.Fatal(err)
	}
	var recent []*venuesv1.Trade // the market's recent trades, oldest first
	for {
		message, err := stream.Recv()
		if err != nil {
			log.Fatal(err)
		}
		if reset := message.GetReset_(); reset != nil {
			recent = reset.GetTrades() // the recent trades: they replace what was held
		}
		for _, trade := range message.GetUpdate().GetTrades() { // new trades: add each one not already held
			held := slices.ContainsFunc(recent, func(each *venuesv1.Trade) bool {
				return trade.GetId() != "" && each.GetId() == trade.GetId()
			})
			if !held {
				recent = append(recent, trade)
			}
		}
		// endregion
		if message.GetUpdate() != nil {
			break
		}
		// region trades
	}
	// endregion
	check(len(recent) > 1, "the venue sent trades")
	fmt.Println("trades", len(recent))
}

func candles(ctx context.Context, gateway *plurex.GatewayClient, instruments []*commonv1.Instrument) {
	ctx, leave := context.WithCancel(ctx)
	defer leave()

	// region candles
	stream, err := gateway.Venues.SubscribeToCandles(ctx, &venuesv1.SubscribeToCandlesRequest{
		VenueId:     "bybit",
		Instruments: instruments,
		PriceKind:   venuesv1.PriceKind_PRICE_KIND_TRADED,
		// One of the intervals the market lists in SupportedSubscribeIntervals.
		Interval: venuesv1.CandleInterval_CANDLE_INTERVAL_MINUTE_1,
	})
	if err != nil {
		log.Fatal(err)
	}
	var held []*venuesv1.Candle // oldest first: the last is the one now forming
	for {
		message, err := stream.Recv()
		if err != nil {
			log.Fatal(err)
		}
		if reset := message.GetReset_(); reset != nil {
			held = reset.GetCandles() // the recent candles: they replace what was held
		}
		for _, candle := range message.GetUpdate().GetCandles() {
			// The candle now forming has changed, or it is complete and this is the next one.
			last := len(held) - 1
			if last >= 0 && held[last].GetStartAt().AsTime().Equal(candle.GetStartAt().AsTime()) {
				held = held[:last]
			}
			held = append(held, candle)
		}
		// endregion
		if message.GetUpdate() != nil {
			break
		}
		// region candles
	}
	// endregion
	check(len(held) > 0, "the venue sent candles")
	fmt.Println("candles", len(held))
}

// region order-book

// side is one side of the book: the total size at each price.
type side map[string]decimal.Decimal

func (s side) apply(levels []*venuesv1.OrderBookLevel) error {
	for _, level := range levels {
		price, err := decimal.NewFromString(level.GetPrice())
		if err != nil {
			return err
		}
		size, err := decimal.NewFromString(level.GetSize())
		if err != nil {
			return err
		}
		if size.IsZero() {
			delete(s, price.String()) // one price can be written in more than one way
		} else {
			s[price.String()] = size
		}
	}
	return nil
}

// best is the best price of a side, by decimal.Max for bids and decimal.Min for asks, or zero if the side is empty.
func (s side) best(pick func(decimal.Decimal, ...decimal.Decimal) decimal.Decimal) decimal.Decimal {
	var prices []decimal.Decimal
	for price := range s {
		prices = append(prices, decimal.RequireFromString(price))
	}
	if len(prices) == 0 {
		return decimal.Zero
	}
	return pick(prices[0], prices[1:]...)
}

// followBook keeps the book from one stream until it ends, and answers with why it ended.
func followBook(ctx context.Context, gateway *plurex.GatewayClient, instruments []*commonv1.Instrument) error {
	stream, err := gateway.Venues.SubscribeToOrderBookL2S(ctx, &venuesv1.SubscribeToOrderBookL2SRequest{
		VenueId: "bybit", Instruments: instruments,
	})
	if err != nil {
		return err
	}
	bids, asks := side{}, side{}
	for {
		message, err := stream.Recv()
		if err != nil {
			return err
		}
		newBids, newAsks := message.GetUpdate().GetBids(), message.GetUpdate().GetAsks()
		if reset := message.GetReset_(); reset != nil {
			clear(bids) // the whole book: drop what was held
			clear(asks)
			newBids, newAsks = reset.GetBids(), reset.GetAsks()
		}
		if err := errors.Join(bids.apply(newBids), asks.apply(newAsks)); err != nil {
			return err
		}
		fmt.Println("bid", bids.best(decimal.Max), "ask", asks.best(decimal.Min))
	}
}

// endregion

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
