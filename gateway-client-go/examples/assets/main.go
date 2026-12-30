// Find which asset a host's name stands for, and the name another host uses for that asset.
//
// A host gives every asset under its own name. Start a gateway that has the asset catalogue's plugin first: the image
// `-all` holds it. This example needs no API key.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./assets
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package main

// region setup
import (
	"cmp"
	"context"
	"fmt"
	"log"
	"os"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	assetsv1 "github.com/plurex/plurex-sdk/gateway-client-go/assets/v1"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
)

// endregion

func main() {
	// region setup
	ctx := context.Background()
	address := cmp.Or(os.Getenv("PLUREX_GATEWAY"), "localhost:7070")
	conn, err := grpc.NewClient(address, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		log.Fatal(err)
	}
	defer conn.Close()
	gateway := plurex.NewGatewayClient(conn)
	// endregion

	// region find-asset
	// Bybit calls Raydium RAYDIUM. The catalogue's identifier for it is RAY.
	found, err := gateway.Assets.FindAsset(ctx, &assetsv1.FindAssetRequest{HostId: "bybit", Name: "RAYDIUM"})
	if err != nil {
		log.Fatal(err)
	}
	asset := found.GetAsset()
	fmt.Println(asset.GetId())
	// endregion
	check(asset.GetId() == "RAY", "RAYDIUM is RAY")

	// region find-name
	// The name another host uses for the same asset, in a perpetual.
	named, err := gateway.Assets.FindName(ctx, &assetsv1.FindNameRequest{
		HostId: "bybit-paper", AssetId: asset.GetId(), Type: commonv1.InstrumentType_INSTRUMENT_TYPE_PERP,
	})
	if err != nil {
		log.Fatal(err)
	}
	if named.Name != nil {
		fmt.Println(named.GetName())
	}
	// endregion
	check(named.GetName() == "RAYDIUM", "the paper host uses the same name")

	// region no-asset
	// 1000PEPE is a unit that a perpetual is quoted in, so the catalogue has no asset for it.
	unit, err := gateway.Assets.FindAsset(ctx, &assetsv1.FindAssetRequest{HostId: "bybit", Name: "1000PEPE"})
	if err != nil {
		log.Fatal(err)
	}
	if unit.GetAsset() == nil {
		fmt.Println("1000PEPE has no asset")
	}
	// endregion
	check(unit.GetAsset() == nil, "1000PEPE is not an asset")
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
