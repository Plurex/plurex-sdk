// Compare a paper host with the host it models: their capabilities, and one market's order rules and settings.
//
// Start a gateway that has the paper plugin and the plugin of the exchange that the paper host bybit-paper models. This
// example needs no API key, because reading hosts and markets needs none.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./compare_hosts
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
package main

import (
	"cmp"
	"context"
	"encoding/json"
	"fmt"
	"log"
	"maps"
	"os"
	"slices"
	"strings"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/protobuf/encoding/protojson"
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
	// endregion

	// region compare
	listed, err := gateway.Hosts.ListHosts(ctx, &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	hosts := map[string]*hostsv1.Host{}
	for _, host := range listed.GetItems() {
		hosts[host.GetId()] = host
	}
	paper := hosts["bybit-paper"]
	model := hosts[paper.GetPaper().GetModelHostId()]

	fmt.Println("Capabilities")
	printDifferences(paper.GetCapabilities(), model.GetCapabilities())

	btcPerp := &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}
	paperMarket, err := gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{
		HostId: paper.GetId(), Instrument: btcPerp,
	})
	if err != nil {
		log.Fatal(err)
	}
	modelMarket, err := gateway.Hosts.GetMarket(ctx, &hostsv1.GetMarketRequest{
		HostId: model.GetId(), Instrument: btcPerp,
	})
	if err != nil {
		log.Fatal(err)
	}

	fmt.Println("Order rules and settings")
	printDifferences(paperMarket.GetMarket(), modelMarket.GetMarket())
	// endregion

	// Two hosts differ at least in their IDs.
	check(slices.Contains(differences(paper, model), "id: paper=bybit-paper model="+model.GetId()), "the IDs differ")
}

// region setup

// flat puts a message's JSON in fields, as dotted field names and their values. A field that is false or absent is left
// out.
func flat(value any, name string, fields map[string]string) {
	switch value := value.(type) {
	case map[string]any:
		for field, inner := range value {
			flat(inner, strings.TrimPrefix(name+"."+field, "."), fields)
		}
	case []any:
		items := make([]string, len(value))
		for i, item := range value {
			items[i] = fmt.Sprint(item)
		}
		slices.Sort(items)
		fields[name] = strings.Join(items, ",")
	default:
		fields[name] = fmt.Sprint(value)
	}
}

// fieldsOf returns a message in the form that flat gives.
func fieldsOf(message proto.Message) map[string]string {
	written, err := protojson.Marshal(message)
	if err != nil {
		log.Fatal(err)
	}
	var read any
	if err := json.Unmarshal(written, &read); err != nil {
		log.Fatal(err)
	}
	fields := map[string]string{}
	flat(read, "", fields)
	return fields
}

// differences returns the fields that differ between two messages, with both values.
func differences(onPaper, onModel proto.Message) []string {
	a, b := fieldsOf(onPaper), fieldsOf(onModel)
	names := map[string]bool{}
	for name := range a {
		names[name] = true
	}
	for name := range b {
		names[name] = true
	}
	var lines []string
	for _, name := range slices.Sorted(maps.Keys(names)) {
		if a[name] != b[name] {
			lines = append(lines, fmt.Sprintf("%s: paper=%s model=%s", name, a[name], b[name]))
		}
	}
	return lines
}

func printDifferences(onPaper, onModel proto.Message) {
	for _, line := range differences(onPaper, onModel) {
		fmt.Println(" ", line)
	}
}

// endregion

// check stops the program if a condition is false.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("check failed: ", what)
	}
}
