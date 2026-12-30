// Package plurex is the Go client of the Plurex SDK.
//
// Plurex is one trading API for many exchanges and brokers. A [GatewayClient] calls a gateway, or Plurex Cloud, over a
// connection that you make with grpc.NewClient. An account is called with a credential: an [APIKeyCredential] or a
// [PaperAPIKeyCredential]. [ErrorDetail] reads the error that a failed call carries.
//
// The requests and responses are in the packages execution/hosts/v1, execution/venues/v1, paper/v1 and assets/v1.
// What they share is in common/v1.
package plurex

import (
	"context"

	"google.golang.org/grpc"
	"google.golang.org/grpc/metadata"

	assetsv1 "github.com/plurex/plurex-sdk/gateway-client-go/assets/v1"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
	venuesv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/venues/v1"
	paperv1 "github.com/plurex/plurex-sdk/gateway-client-go/paper/v1"
)

//go:generate env GOTOOLCHAIN=go1.26.0 buf generate

// CredentialMetadataKey is the metadata entry a credential is sent in, as a serialized plurex.common.v1.Credential.
const CredentialMetadataKey = "plurex-credential-bin"

// GatewayClient is a client of one gateway, or of Plurex Cloud, over a connection that you make and close. Plurex Cloud
// serves the same contract for its paper hosts.
//
// Reading the hosts and their markets needs no credential. You read a venue's market data through Venues, or through
// VenuesWith if the venue takes a credential. You read and trade an account through Account, with its credential, which
// you keep: neither this client nor a gateway stores one. You fund a paper account, and choose its fees, through
// PaperAccount. You find which asset a host's name stands for, and what another host calls that asset, through Assets.
//
// A request is sent as you give it. The gateway checks it against the rules written in the contract: one that breaks a
// rule fails with codes.InvalidArgument.
type GatewayClient struct {
	// Hosts reads the hosts the gateway trades on, and their markets.
	Hosts hostsv1.HostServiceClient

	// Venues reads the venues the gateway reads, their markets, and what each venue reports about them, for the venues
	// that take no credential or do not require one.
	Venues venuesv1.VenueServiceClient

	// Assets reads the asset catalogue: which asset a host's name stands for, and the name another host uses for the
	// same asset. A host gives every asset under its own name, so use this where your program works across hosts. It
	// needs no credential. A gateway serves it when it has the asset catalogue's plugin, which the image -all holds;
	// where it is not served, each call fails with codes.Unimplemented.
	Assets assetsv1.AssetServiceClient

	conn grpc.ClientConnInterface
}

// NewGatewayClient makes a client over conn, which is a *grpc.ClientConn that you keep and close. Clients made over one
// connection share it.
func NewGatewayClient(conn grpc.ClientConnInterface) *GatewayClient {
	return &GatewayClient{
		Hosts:  hostsv1.NewHostServiceClient(conn),
		Venues: venuesv1.NewVenueServiceClient(conn),
		Assets: assetsv1.NewAssetServiceClient(conn),
		conn:   conn,
	}
}

// VenuesWith is the same as Venues, with credential carried on every call. A venue says which provider's key it takes,
// and the credential names that provider. A venue that takes none ignores it.
func (c *GatewayClient) VenuesWith(credential AccountCredential) venuesv1.VenueServiceClient {
	return venuesv1.NewVenueServiceClient(carrying{c.conn, credential})
}

// Account is the account that credential is the key to, on the host of the provider it names. Every call on what this
// returns carries the credential in its metadata, never in a message.
func (c *GatewayClient) Account(credential AccountCredential) hostsv1.AccountServiceClient {
	return hostsv1.NewAccountServiceClient(carrying{c.conn, credential})
}

// PaperAccount has the calls only a paper account has, for the account that credential is the key to: adding and
// removing its simulated funds, and choosing the fees it is charged. The type of credential stops an exchange's key
// from being sent here.
func (c *GatewayClient) PaperAccount(credential *PaperAPIKeyCredential) paperv1.PaperAccountServiceClient {
	return paperv1.NewPaperAccountServiceClient(carrying{c.conn, credential})
}

// carrying is a connection with a credential beside the caller's own metadata on every call.
type carrying struct {
	conn       grpc.ClientConnInterface
	credential AccountCredential
}

func (c carrying) Invoke(ctx context.Context, method string, args, reply any, opts ...grpc.CallOption) error {
	return c.conn.Invoke(c.with(ctx), method, args, reply, opts...)
}

func (c carrying) NewStream(
	ctx context.Context, desc *grpc.StreamDesc, method string, opts ...grpc.CallOption,
) (grpc.ClientStream, error) {
	return c.conn.NewStream(c.with(ctx), desc, method, opts...)
}

func (c carrying) with(ctx context.Context) context.Context {
	return metadata.AppendToOutgoingContext(ctx, CredentialMetadataKey, c.credential.serialized())
}
