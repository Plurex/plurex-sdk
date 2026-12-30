// From paper to live: the address, the host ID and the credential are all that a program changes.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as
// BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The
// paper account is on the paper host bybit-paper. It reads both accounts and places no order.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./paper_to_live
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
package main

import (
	"cmp"
	"context"
	"log"
	"os"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/credentials/insecure"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
)

// endregion

func main() {
	paper()
	live()
}

func paper() {
	// region swap
	// Paper
	conn, err := grpc.NewClient(
		"app.plurex.io:443", grpc.WithTransportCredentials(credentials.NewClientTLSFromCert(nil, "")))
	if err != nil {
		log.Fatal(err)
	}
	hostID := "bybit-paper"
	credential, err := plurex.NewPaperAPIKeyCredential(
		"bybit-paper", os.Getenv("PLUREX_PAPER_KEY"), os.Getenv("PLUREX_PAPER_SECRET"))
	// endregion
	if err != nil {
		log.Fatal(err)
	}

	// A connection is made at its first call, so nothing is sent to Plurex Cloud. The paper account is read through the
	// gateway, which is the other address the page gives for it.
	conn.Close()
	read(hostID, credential)
}

func live() {
	address := gatewayAddress()
	// region swap

	// Live
	conn, err := grpc.NewClient(address, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		log.Fatal(err)
	}
	hostID := "bybit"
	credential, err := plurex.NewAPIKeyCredential(
		"bybit", os.Getenv("BYBIT_API_KEY"), os.Getenv("BYBIT_API_SECRET"))
	// endregion
	if err != nil {
		log.Fatal(err)
	}

	conn.Close()
	read(hostID, credential)
}

func gatewayAddress() string {
	return cmp.Or(os.Getenv("PLUREX_GATEWAY"), "localhost:7070")
}

// read reads a market of the host and the account's wallets, as a program does on either host.
func read(hostID string, credential plurex.AccountCredential) {
	ctx := context.Background()
	conn, err := grpc.NewClient(gatewayAddress(), grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		log.Fatal(err)
	}
	defer conn.Close()
	gateway := plurex.NewGatewayClient(conn)

	_, err = gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{
		HostId: hostID,
		Instrument: &commonv1.Instrument{
			Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	wallets, err := gateway.Account(credential).ListWallets(ctx, &hostsv1.ListWalletsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	check(len(wallets.GetItems()) > 0, "the account has a wallet")
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
