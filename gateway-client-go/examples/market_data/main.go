// Read a venue's markets, and their books, prices, funding and candles.
//
// Start a gateway that has a venue's plugin first. This example needs no API key, because the venue bybit takes none.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go get github.com/shopspring/decimal
//	go run ./market_data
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

	"github.com/shopspring/decimal"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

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
	// endregion

	// region venues-and-markets
	venues, err := gateway.Venues.ListVenues(ctx, &venuesv1.ListVenuesRequest{})
	if err != nil {
		log.Fatal(err)
	}
	for _, venue := range venues.GetItems() {
		fmt.Println(venue.GetId(), len(venue.GetStreamGroups()), "stream groups")
	}

	perps := &venuesv1.ListMarketsRequest{
		VenueId: "bybit",
		Quote:   proto.String("USDT"),
		Types:   []commonv1.InstrumentType{commonv1.InstrumentType_INSTRUMENT_TYPE_PERP},
	}
	for {
		page, err := gateway.Venues.ListMarkets(ctx, perps)
		if err != nil {
			log.Fatal(err)
		}
		for _, market := range page.GetItems() {
			fmt.Println(market.GetSymbol(), "trading:", market.GetStatus().GetTrading() != nil)
		}
		if page.GetNextCursor() == "" {
			break
		}
		perps.Cursor = page.NextCursor
	}
	// endregion

	// region check
	btcSpot := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Spot_{Spot: &commonv1.Instrument_Spot{}},
	}
	found, err := gateway.Venues.GetMarket(ctx, &venuesv1.GetMarketRequest{VenueId: "bybit", Instrument: btcSpot})
	if err != nil {
		log.Fatal(err)
	}
	data := found.GetMarket().GetData()

	book := data.GetOrderBookL2()
	fmt.Println(book != nil && book.GetSource != nil)
	fmt.Println(data.GetPrices().GetIndex() != nil)
	fmt.Println(data.GetOrderBookL1().GetSubscribeSource())
	// endregion
	check(found.GetMarket().GetStatus().GetTrading() != nil, "the market is trading")

	// region reads
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}

	l2, err := gateway.Venues.GetOrderBookL2(ctx, &venuesv1.GetOrderBookL2Request{
		VenueId: "bybit", Instrument: btcPerp,
	})
	if err != nil {
		log.Fatal(err)
	}
	bids, asks := l2.GetOrderBook().GetBids(), l2.GetOrderBook().GetAsks()
	if len(bids) > 0 && len(asks) > 0 {
		fmt.Println("best bid", bids[0].GetPrice(), "best ask", asks[0].GetPrice(), "levels", len(bids))
	}

	price, err := gateway.Venues.GetPrice(ctx, &venuesv1.GetPriceRequest{
		VenueId: "bybit", Instrument: btcPerp, Kind: venuesv1.PriceKind_PRICE_KIND_MARK,
	})
	if err != nil {
		log.Fatal(err)
	}
	mark := price.GetPrice()
	if mark != nil {
		fmt.Println("mark", mark.GetPrice(), "observed", mark.GetObservedAt().AsTime())
	}
	// endregion
	check(len(bids) > 0 && len(asks) > 0, "the book has two sides")
	check(decimal.RequireFromString(bids[0].GetPrice()).LessThan(decimal.RequireFromString(asks[0].GetPrice())),
		"the best bid is under the best ask")
	check(mark.GetPrice() != "", "the venue gives a mark price")

	funded := 0
	// region funding
	for _, venue := range venues.GetItems() {
		onVenue, err := gateway.Venues.GetMarket(ctx, &venuesv1.GetMarketRequest{
			VenueId: venue.GetId(), Instrument: btcPerp,
		})
		if err != nil {
			log.Fatal(err)
		}
		next, err := gateway.Venues.GetIndicativeFunding(ctx, &venuesv1.GetIndicativeFundingRequest{
			VenueId: venue.GetId(), Instrument: btcPerp,
		})
		if err != nil {
			log.Fatal(err)
		}
		interval := onVenue.GetMarket().GetFundingTerms().GetInterval()
		if next.GetFunding().GetRate() == "" || interval == nil {
			continue
		}
		rate, err := decimal.NewFromString(next.GetFunding().GetRate())
		if err != nil {
			log.Fatal(err)
		}
		perDay := rate.Mul(decimal.NewFromInt(86400)).Div(decimal.NewFromInt(interval.GetSeconds()))
		fmt.Println(venue.GetId(), rate, "every", interval.AsDuration(), "=", perDay, "a day")
		// endregion
		funded++
		// region funding
	}
	// endregion
	check(funded > 0, "a venue has a funding rate")

	// region candles
	before := time.Now().Add(-time.Hour)
	page, err := gateway.Venues.ListCandles(ctx, &venuesv1.ListCandlesRequest{
		VenueId:   "bybit",
		PriceKind: venuesv1.PriceKind_PRICE_KIND_TRADED,
		Interval:  venuesv1.CandleInterval_CANDLE_INTERVAL_HOUR_1,
		Query: &venuesv1.ListCandlesRequest_ByInstrumentBefore_{
			ByInstrumentBefore: &venuesv1.ListCandlesRequest_ByInstrumentBefore{
				Instrument: btcPerp, Before: timestamppb.New(before),
			},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, candle := range page.GetItems() {
		fmt.Println(candle.GetStartAt().AsTime(),
			candle.GetOpen(), candle.GetHigh(), candle.GetLow(), candle.GetClose())
	}
	// endregion
	check(len(page.GetItems()) > 0 && !page.GetItems()[0].GetEndAt().AsTime().After(before),
		"the candles are complete before the time asked for")
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
