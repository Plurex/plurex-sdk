// Do what only a paper account can: add and remove its simulated funds, and choose and read its fees. Then set its
// leverage in one market, as on any account.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper, and its key was made with
// Trading, Funding and Settings.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go get github.com/shopspring/decimal
//	go run ./paper_account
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

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
	paperv1 "github.com/plurex/plurex-sdk/gateway-client-go/paper/v1"
)

// endregion

import "github.com/shopspring/decimal"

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

	// The credential names the paper host's provider and holds the paper API key. It is all that says which account a
	// call is for.
	credential, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	if err != nil {
		log.Fatal(err)
	}
	paper := gateway.PaperAccount(credential) // the calls only a paper account has
	account := gateway.Account(credential)    // the calls every account has
	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}
	// endregion

	// region fund
	deposit, err := paper.Deposit(ctx, &paperv1.DepositRequest{
		Amount: &commonv1.AssetValue{Asset: "USDT", Value: "10000"},
	})
	if err != nil {
		log.Fatal(err)
	}
	wallet := deposit.GetWallet()
	fmt.Println(wallet.GetAsset(), wallet.GetTotal(), wallet.GetAvailable())

	withdrawal, err := paper.Withdraw(ctx, &paperv1.WithdrawRequest{
		Amount: &commonv1.AssetValue{Asset: "USDT", Value: "2500"},
	})
	if err != nil {
		log.Fatal(err)
	}
	// endregion
	taken := decimal.RequireFromString(wallet.GetTotal()).
		Sub(decimal.RequireFromString(withdrawal.GetWallet().GetTotal()))
	check(taken.Equal(decimal.NewFromInt(2500)), "the withdrawal is taken from the wallet")

	// region fee-tier
	read, err := paper.GetFeeSettings(ctx, &paperv1.GetFeeSettingsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	settings := read.GetFeeSettings()
	for _, tier := range settings.GetTiers() {
		rates := tier.GetDefaultRates()
		fmt.Println(tier.GetId() == settings.GetSelectedTier(), tier.GetId(), tier.GetName(),
			rates.GetMakerPercent(), rates.GetTakerPercent())
	}

	changed, err := paper.SetFeeTier(ctx, &paperv1.SetFeeTierRequest{Tier: 2})
	if err != nil {
		log.Fatal(err)
	}
	// endregion
	check(changed.GetFeeSettings().GetSelectedTier() == 2, "the tier is chosen")
	// The account goes back to the tier it was on.
	if _, err = paper.SetFeeTier(ctx, &paperv1.SetFeeTierRequest{Tier: settings.GetSelectedTier()}); err != nil {
		log.Fatal(err)
	}

	// region fee-rates
	charged, err := paper.GetFeeRates(ctx, &paperv1.GetFeeRatesRequest{Instrument: btcPerp})
	if err != nil {
		log.Fatal(err)
	}
	rates := charged.GetRates()
	fmt.Println(rates.GetMakerPercent(), rates.GetTakerPercent(), rates.GetFractionDigits())
	// endregion

	// region leverage
	set, err := account.SetMarketLeverage(ctx, &hostsv1.SetMarketLeverageRequest{Instrument: btcPerp, Leverage: "10"})
	if err != nil {
		log.Fatal(err)
	}
	if leverage := set.GetLeverageSetting().GetEnabled(); leverage != nil {
		fmt.Println(leverage.GetLeverage())
	}
	// endregion
	check(set.GetLeverageSetting().GetEnabled().GetLeverage() == "10", "the leverage is set")
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
