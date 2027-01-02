using System.Collections.Concurrent;
using Grpc.Core;
using Grpc.Net.Client;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Plurex.Assets.V1;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;
using Plurex.Execution.Venues.V1;
using Plurex.Paper.V1;
using RpcStatus = Google.Rpc.Status;

namespace Plurex.Tests;

/// <summary>A gateway faked here: a gRPC server in this process, on loopback, that keeps what it is asked.</summary>
public sealed class FakeGateway : IAsyncLifetime
{
    internal static readonly Instrument BtcPerp = new()
    {
        Base = "BTC",
        Quote = "USDT",
        Perp = new Instrument.Types.Perp(),
    };

    private WebApplication _app = null!;

    internal ConcurrentDictionary<string, Metadata> Metadata { get; } = new();

    internal GrpcChannel Channel { get; private set; } = null!;

    public async ValueTask InitializeAsync()
    {
        var builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(kestrel =>
            kestrel.Listen(System.Net.IPAddress.Loopback, 0, at =>
                at.Protocols = HttpProtocols.Http2
            )
        );
        builder.Services.AddGrpc();
        builder.Services.AddSingleton(this);
        _app = builder.Build();
        _app.MapGrpcService<Hosts>();
        _app.MapGrpcService<Accounts>();
        _app.MapGrpcService<Venues>();
        _app.MapGrpcService<Assets>();
        _app.MapGrpcService<PaperAccounts>();
        await _app.StartAsync();
        var addresses = _app
            .Services.GetRequiredService<IServer>()
            .Features.Get<IServerAddressesFeature>()!;
        Channel = GrpcChannel.ForAddress(addresses.Addresses.Single());
    }

    public async ValueTask DisposeAsync()
    {
        Channel.Dispose();
        await _app.DisposeAsync();
    }

    /// <summary>The credential the call arrived with; null if it carried none.</summary>
    internal Credential? Credential(string method) =>
        Metadata[method].GetValueBytes(GatewayClient.CredentialMetadataKey) is { } sent
            ? Common.V1.Credential.Parser.ParseFrom(sent)
            : null;

    private void Asked(string method, ServerCallContext context) =>
        Metadata[method] = context.RequestHeaders;

    /// <summary>A failure as a gateway makes one: the error in the details of the status.</summary>
    private static RpcException Refusal(StatusCode code, ErrorDetail detail) =>
        new RpcStatus
        {
            Code = (int)code,
            Message = detail.Message,
            Details = { Google.Protobuf.WellKnownTypes.Any.Pack(detail) },
        }.ToRpcException();

    private sealed class Hosts(FakeGateway gateway) : HostService.HostServiceBase
    {
        public override Task<ListHostsResponse> ListHosts(
            ListHostsRequest request,
            ServerCallContext context
        )
        {
            gateway.Asked("ListHosts", context);
            return Task.FromResult(new ListHostsResponse { Items = { new Host { Id = "bybit" } } });
        }

        public override Task<Execution.Hosts.V1.ListMarketsResponse> ListMarkets(
            Execution.Hosts.V1.ListMarketsRequest request,
            ServerCallContext context
        )
        {
            gateway.Asked("ListMarkets", context);
            throw Refusal(
                StatusCode.NotFound,
                new ErrorDetail
                {
                    Code = "NOT_FOUND",
                    Message = $"No host {request.HostId}",
                    RetryAfter = Google.Protobuf.WellKnownTypes.Duration.FromTimeSpan(
                        TimeSpan.FromSeconds(9)
                    ),
                    Instruments = { BtcPerp },
                }
            );
        }

        // A failure with no error in its status, as a proxy or the network makes one.
        public override Task<Execution.Hosts.V1.GetMarketResponse> GetMarket(
            Execution.Hosts.V1.GetMarketRequest request,
            ServerCallContext context
        ) => throw new RpcException(new Status(StatusCode.Unavailable, "connection lost"));
    }

    private sealed class Accounts(FakeGateway gateway) : AccountService.AccountServiceBase
    {
        public override Task<ListWalletsResponse> ListWallets(
            ListWalletsRequest request,
            ServerCallContext context
        )
        {
            gateway.Asked("ListWallets", context);
            var wallet = new Wallet
            {
                Id = "wallet-usdt",
                Asset = "USDT",
                Total = "100",
                Available = "100",
            };
            return Task.FromResult(new ListWalletsResponse { Items = { wallet } });
        }
    }

    private sealed class Venues(FakeGateway gateway) : VenueService.VenueServiceBase
    {
        public override Task<ListVenuesResponse> ListVenues(
            ListVenuesRequest request,
            ServerCallContext context
        )
        {
            gateway.Asked("ListVenues", context);
            return Task.FromResult(new ListVenuesResponse());
        }

        public override Task<ListFundingPeriodsResponse> ListFundingPeriods(
            ListFundingPeriodsRequest request,
            ServerCallContext context
        ) =>
            Task.FromResult(
                new ListFundingPeriodsResponse
                {
                    Items =
                    {
                        new FundingPeriod
                        {
                            Rate = "0.0001",
                            SettlementPrice = "50010",
                            SettlementPriceKind = PriceKind.Mark,
                        },
                    },
                }
            );

        public override async Task SubscribeToPrices(
            SubscribeToPricesRequest request,
            IServerStreamWriter<SubscribeToPricesResponse> prices,
            ServerCallContext context
        )
        {
            gateway.Asked("SubscribeToPrices", context);
            Assert.Equal("bybit", request.VenueId);
            await prices.WriteAsync(
                new SubscribeToPricesResponse { Instrument = request.Instruments[0] }
            );
        }
    }

    private sealed class Assets(FakeGateway gateway) : AssetService.AssetServiceBase
    {
        public override Task<FindAssetResponse> FindAsset(
            FindAssetRequest request,
            ServerCallContext context
        )
        {
            gateway.Asked("FindAsset", context);
            var asset = new Asset { Id = "RAY", Category = AssetCategory.Crypto };
            return Task.FromResult(new FindAssetResponse { Asset = asset });
        }
    }

    private sealed class PaperAccounts(FakeGateway gateway)
        : PaperAccountService.PaperAccountServiceBase
    {
        public override Task<DepositResponse> Deposit(
            DepositRequest request,
            ServerCallContext context
        )
        {
            gateway.Asked("Deposit", context);
            var wallet = new Wallet
            {
                Id = "wallet-usdt",
                Asset = request.Amount.Asset,
                Total = request.Amount.Value,
                Available = request.Amount.Value,
            };
            return Task.FromResult(new DepositResponse { Wallet = wallet });
        }
    }
}
