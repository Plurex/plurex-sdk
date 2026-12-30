// Connect to a gateway that serves TLS, trusting the certificate chain it was given.
//
// Start a gateway that serves TLS at gateway.internal.example:7070, and put its certificate chain in tls/chain.pem.
// This example needs no API key, because listing hosts needs none.
//
//	go get github.com/plurex/plurex-sdk/gateway-client-go
//	go run ./tls
//
// To call a gateway that serves in plaintext instead, set PLUREX_GATEWAY to its address.

// region setup
package main

import (
	"context"
	"log"
	"os"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/credentials/insecure"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
)

// endregion

func main() {
	// PLUREX_GATEWAY is set where the examples are checked, to call a gateway instead.
	conn := overTLS()
	if plaintext := os.Getenv("PLUREX_GATEWAY"); plaintext != "" {
		var err error
		conn, err = grpc.NewClient(plaintext, grpc.WithTransportCredentials(insecure.NewCredentials()))
		if err != nil {
			log.Fatal(err)
		}
	}
	defer conn.Close()

	gateway := plurex.NewGatewayClient(conn)
	hosts, err := gateway.Hosts.ListHosts(context.Background(), &hostsv1.ListHostsRequest{})
	if err != nil {
		log.Fatal(err)
	}
	check(len(hosts.GetItems()) > 0, "the gateway has a host")
}

func overTLS() *grpc.ClientConn {
	if os.Getenv("PLUREX_GATEWAY") != "" {
		return nil
	}
	// region setup
	chain, err := credentials.NewClientTLSFromFile("tls/chain.pem", "")
	if err != nil {
		log.Fatal(err)
	}
	conn, err := grpc.NewClient("gateway.internal.example:7070", grpc.WithTransportCredentials(chain))
	if err != nil {
		log.Fatal(err)
	}
	// endregion
	return conn
}

// check stops the program when what an example shows is not so.
func check(ok bool, what string) {
	if !ok {
		log.Fatal("not so: ", what)
	}
}
