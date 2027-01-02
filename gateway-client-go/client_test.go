package plurex_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"io"
	"net"
	"os"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/durationpb"

	plurex "github.com/plurex/plurex-sdk/gateway-client-go"
	assetsv1 "github.com/plurex/plurex-sdk/gateway-client-go/assets/v1"
	commonv1 "github.com/plurex/plurex-sdk/gateway-client-go/common/v1"
	hostsv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/hosts/v1"
	venuesv1 "github.com/plurex/plurex-sdk/gateway-client-go/execution/venues/v1"
	paperv1 "github.com/plurex/plurex-sdk/gateway-client-go/paper/v1"
)

func btcPerp() *commonv1.Instrument {
	return &commonv1.Instrument{
		Base: "BTC", Quote: "USDT", Type: &commonv1.Instrument_Perp_{Perp: &commonv1.Instrument_Perp{}},
	}
}

// asked is what the fake gateway was asked: each call's metadata, by method.
type asked struct {
	mutex sync.Mutex
	calls map[string]metadata.MD
}

func (a *asked) note(ctx context.Context, method string) {
	a.mutex.Lock()
	defer a.mutex.Unlock()
	sent, _ := metadata.FromIncomingContext(ctx)
	a.calls[method[strings.LastIndex(method, "/")+1:]] = sent
}

func (a *asked) metadata(t *testing.T, method string) metadata.MD {
	t.Helper()
	a.mutex.Lock()
	defer a.mutex.Unlock()
	sent, ok := a.calls[method]
	if !ok {
		t.Fatalf("%s was not called", method)
	}
	return sent
}

// credential is the credential a call arrived with; nil if it carried none.
func (a *asked) credential(t *testing.T, method string) *commonv1.Credential {
	t.Helper()
	sent := a.metadata(t, method).Get(plurex.CredentialMetadataKey)
	if len(sent) == 0 {
		return nil
	}
	if len(sent) > 1 {
		t.Fatalf("%s carried %d credentials", method, len(sent))
	}
	read := &commonv1.Credential{}
	if err := proto.Unmarshal([]byte(sent[0]), read); err != nil {
		t.Fatal(err)
	}
	return read
}

type hosts struct {
	hostsv1.UnimplementedHostServiceServer
}

func (hosts) ListHosts(context.Context, *hostsv1.ListHostsRequest) (*hostsv1.ListHostsResponse, error) {
	return &hostsv1.ListHostsResponse{Items: []*hostsv1.Host{{Id: "bybit"}}}, nil
}

// ListMarkets refuses as a gateway does: with the error in the details of the status.
func (hosts) ListMarkets(_ context.Context, r *hostsv1.ListMarketsRequest) (*hostsv1.ListMarketsResponse, error) {
	message := "No host " + r.GetHostId()
	refusal, err := status.New(codes.NotFound, message).
		WithDetails(&commonv1.ErrorDetail{
			Code: "NOT_FOUND", Message: message,
			RetryAfter: durationpb.New(9 * time.Second), Instruments: []*commonv1.Instrument{btcPerp()},
		})
	if err != nil {
		return nil, err
	}
	return nil, refusal.Err()
}

// GetMarket fails with no error in its status, as a proxy or the network makes one.
func (hosts) GetMarket(context.Context, *hostsv1.GetMarketRequest) (*hostsv1.GetMarketResponse, error) {
	return nil, status.Error(codes.Unavailable, "connection lost")
}

type accounts struct {
	hostsv1.UnimplementedAccountServiceServer
}

func (accounts) ListWallets(context.Context, *hostsv1.ListWalletsRequest) (*hostsv1.ListWalletsResponse, error) {
	return &hostsv1.ListWalletsResponse{
		Items: []*hostsv1.Wallet{{Id: "wallet-usdt", Asset: "USDT", Total: "100", Available: "100"}},
	}, nil
}

type venues struct {
	venuesv1.UnimplementedVenueServiceServer
}

func (venues) ListVenues(context.Context, *venuesv1.ListVenuesRequest) (*venuesv1.ListVenuesResponse, error) {
	return &venuesv1.ListVenuesResponse{}, nil
}

func (venues) ListFundingPeriods(
	context.Context, *venuesv1.ListFundingPeriodsRequest,
) (*venuesv1.ListFundingPeriodsResponse, error) {
	period := &venuesv1.FundingPeriod{
		Rate: "0.0001", SettlementPrice: proto.String("50010"),
		SettlementPriceKind: venuesv1.PriceKind_PRICE_KIND_MARK.Enum(),
	}
	return &venuesv1.ListFundingPeriodsResponse{Items: []*venuesv1.FundingPeriod{period}}, nil
}

func (venues) SubscribeToPrices(
	r *venuesv1.SubscribeToPricesRequest, stream grpc.ServerStreamingServer[venuesv1.SubscribeToPricesResponse],
) error {
	if r.GetVenueId() != "bybit" {
		return status.Errorf(codes.NotFound, "no venue %q", r.GetVenueId())
	}
	return stream.Send(&venuesv1.SubscribeToPricesResponse{Instrument: r.GetInstruments()[0]})
}

type assets struct {
	assetsv1.UnimplementedAssetServiceServer
}

func (assets) FindAsset(context.Context, *assetsv1.FindAssetRequest) (*assetsv1.FindAssetResponse, error) {
	return &assetsv1.FindAssetResponse{Asset: &assetsv1.Asset{Id: "RAY"}}, nil
}

type paperAccounts struct {
	paperv1.UnimplementedPaperAccountServiceServer
}

func (paperAccounts) Deposit(_ context.Context, r *paperv1.DepositRequest) (*paperv1.DepositResponse, error) {
	amount := r.GetAmount()
	return &paperv1.DepositResponse{
		Wallet: &hostsv1.Wallet{Id: "wallet-usdt", Asset: amount.GetAsset(), Total: amount.GetValue(), Available: amount.GetValue()},
	}, nil
}

// start is a client of a fake gateway, a gRPC server in this process, on loopback.
func start(t *testing.T) (*plurex.GatewayClient, *asked) {
	t.Helper()
	calls := &asked{calls: map[string]metadata.MD{}}
	server := grpc.NewServer(
		grpc.UnaryInterceptor(
			func(ctx context.Context, r any, info *grpc.UnaryServerInfo, handle grpc.UnaryHandler) (any, error) {
				calls.note(ctx, info.FullMethod)
				return handle(ctx, r)
			}),
		grpc.StreamInterceptor(
			func(srv any, stream grpc.ServerStream, info *grpc.StreamServerInfo, handle grpc.StreamHandler) error {
				calls.note(stream.Context(), info.FullMethod)
				return handle(srv, stream)
			}),
	)
	hostsv1.RegisterHostServiceServer(server, hosts{})
	hostsv1.RegisterAccountServiceServer(server, accounts{})
	venuesv1.RegisterVenueServiceServer(server, venues{})
	assetsv1.RegisterAssetServiceServer(server, assets{})
	paperv1.RegisterPaperAccountServiceServer(server, paperAccounts{})

	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go func() { _ = server.Serve(listener) }()
	t.Cleanup(server.Stop)

	conn, err := grpc.NewClient(
		listener.Addr().String(), grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return plurex.NewGatewayClient(conn), calls
}

func must[T any](value T, err error) func(*testing.T) T {
	return func(t *testing.T) T {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
		return value
	}
}

func live(t *testing.T) *plurex.APIKeyCredential {
	t.Helper()
	return must(plurex.NewAPIKeyCredential("bybit", "live-public", "live-secret"))(t)
}

func paper(t *testing.T) *plurex.APIKeyCredential {
	t.Helper()
	return must(plurex.NewAPIKeyCredential("bybit-paper", "plxp_abc", "paper-secret"))(t)
}

func TestAnAccountCallCarriesItsCredentialInTheMetadata(t *testing.T) {
	client, calls := start(t)

	wallets := must(client.Account(paper(t)).ListWallets(t.Context(), &hostsv1.ListWalletsRequest{}))(t)
	if len(wallets.GetItems()) != 1 || wallets.GetItems()[0].GetId() != "wallet-usdt" || wallets.GetItems()[0].GetAsset() != "USDT" {
		t.Errorf("wallets: %v", wallets)
	}

	want := &commonv1.Credential{
		ProviderId: "bybit-paper",
		Credential: &commonv1.Credential_ApiKey_{
			ApiKey: &commonv1.Credential_ApiKey{Key: "plxp_abc", Secret: "paper-secret"},
		},
	}
	if sent := calls.credential(t, "ListWallets"); !proto.Equal(sent, want) {
		t.Errorf("sent %v, want %v", sent, want)
	}
}

func TestEachAccountIsCalledWithItsOwnCredential(t *testing.T) {
	client, calls := start(t)
	onPaper, onLive := client.Account(paper(t)), client.Account(live(t))

	must(onLive.ListWallets(t.Context(), &hostsv1.ListWalletsRequest{}))(t)
	if calls.credential(t, "ListWallets").GetProviderId() != "bybit" {
		t.Error("the live account was not called with its API key")
	}
	must(onPaper.ListWallets(t.Context(), &hostsv1.ListWalletsRequest{}))(t)
	if calls.credential(t, "ListWallets").GetProviderId() != "bybit-paper" {
		t.Error("the paper account was not called with its paper API key")
	}
}

func TestAKeysPassphraseIsSentWhereItHasOneAndOnlyThere(t *testing.T) {
	client, calls := start(t)
	withPassphrase := must(plurex.NewAPIKeyCredentialWithPassphrase("okx", "key", "secret", "sesame"))(t)

	must(client.Account(withPassphrase).ListWallets(t.Context(), &hostsv1.ListWalletsRequest{}))(t)
	if sent := calls.credential(t, "ListWallets").GetApiKey(); sent.GetPassphrase() != "sesame" {
		t.Errorf("passphrase %q", sent.GetPassphrase())
	}
	must(client.Account(live(t)).ListWallets(t.Context(), &hostsv1.ListWalletsRequest{}))(t)
	if calls.credential(t, "ListWallets").GetApiKey().Passphrase != nil {
		t.Error("a passphrase was sent for a key that has none")
	}
}

func TestACallThatIsNotAnAccountsCarriesNoCredential(t *testing.T) {
	client, calls := start(t)

	must(client.Account(live(t)).ListWallets(t.Context(), &hostsv1.ListWalletsRequest{}))(t)
	must(client.Hosts.ListHosts(t.Context(), &hostsv1.ListHostsRequest{}))(t)
	must(client.Assets.FindAsset(t.Context(), &assetsv1.FindAssetRequest{HostId: "bybit", Name: "RAYDIUM"}))(t)
	must(client.Venues.ListVenues(t.Context(), &venuesv1.ListVenuesRequest{}))(t)

	for _, method := range []string{"ListHosts", "FindAsset", "ListVenues"} {
		if calls.credential(t, method) != nil {
			t.Errorf("%s carried a credential", method)
		}
	}
}

func TestAVenueIsCalledWithTheCredentialItTakes(t *testing.T) {
	client, calls := start(t)

	must(client.Venue("bybit", nil).ListVenues(t.Context(), &venuesv1.ListVenuesRequest{}))(t)
	if sent := calls.credential(t, "ListVenues"); sent != nil {
		t.Errorf("sent %v", sent)
	}

	var none *plurex.APIKeyCredential
	must(client.Venue("bybit", none).ListVenues(t.Context(), &venuesv1.ListVenuesRequest{}))(t)
	if sent := calls.credential(t, "ListVenues"); sent != nil {
		t.Errorf("sent %v for a nil credential", sent)
	}
	must(client.Venue("bybit", live(t)).ListVenues(t.Context(), &venuesv1.ListVenuesRequest{}))(t)
	if sent := calls.credential(t, "ListVenues"); sent.GetProviderId() != "bybit" {
		t.Errorf("sent %v", sent)
	}
}

func TestAVenuesClientRefusesARequestThatNamesAnotherVenue(t *testing.T) {
	client, _ := start(t)
	venue := client.Venue("bybit", nil)

	_, read := venue.ListMarkets(t.Context(), &venuesv1.ListMarketsRequest{VenueId: "valr"})
	_, followed := venue.SubscribeToPrices(t.Context(), &venuesv1.SubscribeToPricesRequest{VenueId: "valr"})
	for _, err := range []error{read, followed} {
		refused := status.Convert(err)
		if refused.Code() != codes.InvalidArgument || refused.Message() != "The request names the venue valr, not bybit" {
			t.Errorf("refused with %v", err)
		}
	}
}

func TestAStreamCarriesItsCredentialAndACoinNamedInAnotherScript(t *testing.T) {
	client, calls := start(t)
	instrument := &commonv1.Instrument{
		Base: "币安人生", Quote: "USDT", Type: &commonv1.Instrument_Spot_{Spot: &commonv1.Instrument_Spot{}},
	}

	stream := must(client.Venue("bybit", live(t)).SubscribeToPrices(t.Context(), &venuesv1.SubscribeToPricesRequest{
		Instruments: []*commonv1.Instrument{instrument}, Kind: venuesv1.PriceKind_PRICE_KIND_MARK,
	}))(t)
	if price := must(stream.Recv())(t); !proto.Equal(price.GetInstrument(), instrument) {
		t.Errorf("read %v", price)
	}
	if _, err := stream.Recv(); !errors.Is(err, io.EOF) {
		t.Errorf("the stream ended with %v", err)
	}
	if sent := calls.credential(t, "SubscribeToPrices"); sent.GetProviderId() != "bybit" {
		t.Errorf("sent %v", sent)
	}
}

func TestMetadataAndADeadlineGivenToACallGoWithTheCredential(t *testing.T) {
	client, calls := start(t)
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	ctx = metadata.AppendToOutgoingContext(ctx, "x-trace", "abc")

	must(client.Account(live(t)).ListWallets(ctx, &hostsv1.ListWalletsRequest{}))(t)

	if trace := calls.metadata(t, "ListWallets").Get("x-trace"); !slices.Equal(trace, []string{"abc"}) {
		t.Errorf("x-trace: %v", trace)
	}
	if calls.credential(t, "ListWallets").GetProviderId() != "bybit" {
		t.Error("the credential was not sent")
	}
	if own, _ := metadata.FromOutgoingContext(ctx); len(own.Get(plurex.CredentialMetadataKey)) != 0 {
		t.Error("the caller's context has the credential")
	}
}

func TestAPaperAccountIsFundedWithItsKey(t *testing.T) {
	client, calls := start(t)

	funded := must(client.PaperAccount(paper(t)).Deposit(t.Context(), &paperv1.DepositRequest{
		Amount: &commonv1.AssetValue{Asset: "USDT", Value: "1000"},
	}))(t)
	if funded.GetWallet().GetTotal() != "1000" {
		t.Errorf("wallet: %v", funded.GetWallet())
	}
	if calls.credential(t, "Deposit").GetProviderId() != "bybit-paper" {
		t.Error("the paper API key was not sent")
	}
}

func TestTheErrorOfAFailedCallIsReadFromItsStatus(t *testing.T) {
	client, _ := start(t)

	_, err := client.Hosts.ListMarkets(t.Context(), &hostsv1.ListMarketsRequest{HostId: "nowhere"})
	if status.Code(err) != codes.NotFound {
		t.Errorf("status %v", status.Code(err))
	}
	for _, failed := range []error{err, fmt.Errorf("listing: %w", err)} {
		detail := plurex.ErrorDetail(failed)
		if detail.GetCode() != plurex.CodeNotFound || detail.GetMessage() != "No host nowhere" {
			t.Errorf("read %v from %v", detail, failed)
		}
		if detail.GetRetryAfter().AsDuration() != 9*time.Second {
			t.Errorf("wait %v", detail.GetRetryAfter())
		}
		if refused := detail.GetInstruments(); len(refused) != 1 || !proto.Equal(refused[0], btcPerp()) {
			t.Errorf("instruments %v", refused)
		}
	}
}

func TestAFundingPeriodSaysWhichKindOfPriceItWasSettledAt(t *testing.T) {
	client, _ := start(t)

	request := &venuesv1.ListFundingPeriodsRequest{VenueId: "bybit"}
	listed := must(client.Venues.ListFundingPeriods(t.Context(), request))(t)
	period := listed.GetItems()[0]
	if period.GetSettlementPrice() != "50010" ||
		period.GetSettlementPriceKind() != venuesv1.PriceKind_PRICE_KIND_MARK {
		t.Errorf("read %v", period)
	}
}

func TestAFailureThatCarriesNoErrorHasNone(t *testing.T) {
	client, _ := start(t)

	_, err := client.Hosts.GetMarket(t.Context(), &hostsv1.GetMarketRequest{HostId: "bybit"})
	if status.Code(err) != codes.Unavailable {
		t.Errorf("status %v", status.Code(err))
	}
	for _, failed := range []error{err, errors.New("something else"), nil} {
		if detail := plurex.ErrorDetail(failed); detail != nil || detail.GetCode() != "" {
			t.Errorf("read %v from %v", detail, failed)
		}
	}
}

func TestACredentialNeverShowsItsSecret(t *testing.T) {
	withPassphrase := must(plurex.NewAPIKeyCredentialWithPassphrase("okx", "key", "live-secret", "sesame"))(t)
	for _, credential := range []plurex.AccountCredential{live(t), paper(t), withPassphrase} {
		written := must(json.Marshal(credential))(t)
		held := struct{ hidden plurex.AccountCredential }{credential}
		shown := fmt.Sprintf("%v %+v %#v %s %q %v %+v %#v %s",
			credential, credential, credential, credential, credential, held, held, held, written)
		if !strings.Contains(shown, credential.Key()) {
			t.Errorf("the key is not in %s", shown)
		}
		for _, secret := range []string{"secret", "sesame"} {
			if strings.Contains(shown, secret) {
				t.Errorf("%s shows %q", shown, secret)
			}
		}
	}
}

func TestACredentialWithAPartMissingIsRefusedAndThePartIsNamed(t *testing.T) {
	_, noProvider := plurex.NewAPIKeyCredential("", "key", "secret")
	_, noKey := plurex.NewAPIKeyCredential("bybit", "", "secret")
	_, noSecret := plurex.NewAPIKeyCredential("bybit-paper", "plxp_a", "")
	_, noPassphrase := plurex.NewAPIKeyCredentialWithPassphrase("okx", "key", "secret", "")
	for part, err := range map[string]error{
		"no provider": noProvider, "bybit has no key": noKey, "bybit-paper has no secret": noSecret,
		"okx has no passphrase": noPassphrase,
	} {
		if err == nil || !strings.Contains(err.Error(), part) {
			t.Errorf("%q is not in %v", part, err)
		}
	}
}

func TestTheCodesAreTheOnesTheContractLists(t *testing.T) {
	contract, err := os.ReadFile("../gateway-api/src/main/proto/plurex/common/v1/errors.proto")
	if err != nil {
		t.Skip("the contract is in the repository, not here")
	}
	head, _, _ := strings.Cut(string(contract), "message ErrorDetail")
	var listed []string
	for _, found := range regexp.MustCompile(`(?m)^// {3}([A-Z][A-Z0-9_]*) `).FindAllStringSubmatch(head, -1) {
		listed = append(listed, found[1])
	}

	var ours []string
	file := must(parser.ParseFile(token.NewFileSet(), "errors.go", nil, 0))(t)
	ast.Inspect(file, func(node ast.Node) bool {
		if declared, ok := node.(*ast.ValueSpec); ok {
			value := must(strconv.Unquote(declared.Values[0].(*ast.BasicLit).Value))(t)
			ours = append(ours, value)
			name := strings.ReplaceAll(strings.ToLower(value), "_", "")
			if strings.ToLower(declared.Names[0].Name) != "code"+name {
				t.Errorf("%s is %q", declared.Names[0].Name, value)
			}
		}
		return true
	})

	slices.Sort(listed)
	slices.Sort(ours)
	if len(listed) == 0 || !slices.Equal(listed, ours) {
		t.Errorf("the contract lists %v and errors.go has %v", listed, ours)
	}
}
