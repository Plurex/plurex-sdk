module github.com/plurex/plurex-sdk/gateway-client-go/examples

go 1.26.0

require (
	github.com/plurex/plurex-sdk/gateway-client-go v0.0.0
	github.com/shopspring/decimal v1.6.0
	google.golang.org/grpc v1.86.0
	google.golang.org/protobuf v1.36.12
)

require (
	buf.build/gen/go/bufbuild/protovalidate/protocolbuffers/go v1.36.12-20261204210525-474a40234d2e.2 // indirect
	golang.org/x/net v0.60.0 // indirect
	golang.org/x/sys v0.48.0 // indirect
	golang.org/x/text v0.42.0 // indirect
	google.golang.org/genproto/googleapis/rpc v0.0.0-20260921155816-b14227669459 // indirect
)

replace github.com/plurex/plurex-sdk/gateway-client-go => ../
