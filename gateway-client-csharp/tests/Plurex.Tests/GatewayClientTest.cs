using Grpc.Core;
using Grpc.Core.Interceptors;
using Plurex.Assets.V1;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;
using Plurex.Execution.Venues.V1;
using Plurex.Paper.V1;
using ListMarketsRequest = Plurex.Execution.Hosts.V1.ListMarketsRequest;

namespace Plurex.Tests;

/// <summary>The client against <see cref="FakeGateway"/>, one for each test.</summary>
public sealed class GatewayClientTest : IAsyncLifetime
{
    private static readonly ApiKeyCredential Live = new("bybit", "live-public", "live-secret");
    private static readonly PaperApiKeyCredential Paper = new(
        "bybit-paper",
        "plxp_abc",
        "paper-secret"
    );

    private static readonly Credential LiveAsSent = new()
    {
        ProviderId = "bybit",
        ApiKey = new Credential.Types.ApiKey { Key = "live-public", Secret = "live-secret" },
    };
    private static readonly Credential PaperAsSent = new()
    {
        ProviderId = "bybit-paper",
        PaperApiKey = new Credential.Types.PaperApiKey
        {
            Key = "plxp_abc",
            Secret = "paper-secret",
        },
    };

    private static readonly Instrument BtcPerp = new()
    {
        Base = "BTC",
        Quote = "USDT",
        Perp = new Instrument.Types.Perp(),
    };

    /// <summary>A market order that leaves out reduce_only, which the contract requires.</summary>
    private static readonly SubmitOrderRequest OrderWithoutReduceOnly = new()
    {
        Order = new NewOrder
        {
            Instrument = new Instrument
            {
                Base = "BTC",
                Quote = "USDT",
                Spot = new Instrument.Types.Spot(),
            },
            Side = OrderSide.Buy,
            Market = new NewOrder.Types.Market
            {
                Sizing = new MarketSizing { Size = "0.01" },
                TimeInForce = MarketOrderTif.Ioc,
            },
        },
    };

    private static readonly SubscribeToPricesRequest MarkPrices = new()
    {
        VenueId = "bybit",
        Instruments = { BtcPerp },
        Kind = PriceKind.Mark,
    };

    private readonly FakeGateway _gateway = new();
    private GatewayClient _client = null!;

    private static CancellationToken Stop => TestContext.Current.CancellationToken;

    public async ValueTask InitializeAsync()
    {
        await _gateway.InitializeAsync();
        _client = new GatewayClient(_gateway.Channel);
    }

    public ValueTask DisposeAsync() => _gateway.DisposeAsync();

    [Fact]
    public async Task An_account_call_carries_its_credential_in_the_metadata()
    {
        var wallets = await _client.Account(Paper).ListWalletsAsync(new(), cancellationToken: Stop);

        Assert.Equal(["USDT"], wallets.Items.Select(wallet => wallet.Asset));
        Assert.Equal(PaperAsSent, _gateway.Credential("ListWallets"));
    }

    [Fact]
    public async Task Each_account_is_called_with_its_own_credential()
    {
        var onPaper = _client.Account(Paper);
        var onLive = _client.Account(Live);

        await onLive.ListWalletsAsync(new(), cancellationToken: Stop);
        Assert.Equal(LiveAsSent, _gateway.Credential("ListWallets"));
        await onPaper.ListWalletsAsync(new(), cancellationToken: Stop);
        Assert.Equal(PaperAsSent, _gateway.Credential("ListWallets"));
    }

    [Fact]
    public async Task A_keys_passphrase_is_sent_where_it_has_one()
    {
        var withPassphrase = new ApiKeyCredential("okx", "live-public", "live-secret", "sesame");

        await _client.Account(withPassphrase).ListWalletsAsync(new(), cancellationToken: Stop);
        Assert.Equal("sesame", _gateway.Credential("ListWallets")!.ApiKey.Passphrase);

        await _client.Account(Live).ListWalletsAsync(new(), cancellationToken: Stop);
        Assert.False(_gateway.Credential("ListWallets")!.ApiKey.HasPassphrase);
    }

    [Fact]
    public async Task A_call_that_is_not_an_accounts_carries_no_credential()
    {
        await _client.Account(Live).ListWalletsAsync(new(), cancellationToken: Stop);

        var hosts = await _client.Hosts.ListHostsAsync(new(), cancellationToken: Stop);

        Assert.Equal(["bybit"], hosts.Items.Select(host => host.Id));
        Assert.Null(_gateway.Credential("ListHosts"));
    }

    [Fact]
    public async Task A_venue_is_called_without_a_credential_or_with_the_one_it_takes()
    {
        await _client.Venues.ListVenuesAsync(new(), cancellationToken: Stop);
        Assert.Null(_gateway.Credential("ListVenues"));

        await _client.VenuesWith(Live).ListVenuesAsync(new(), cancellationToken: Stop);
        Assert.Equal(LiveAsSent, _gateway.Credential("ListVenues"));
    }

    [Fact]
    public async Task A_stream_carries_its_credential()
    {
        using var stream = _client
            .VenuesWith(Live)
            .SubscribeToPrices(MarkPrices, cancellationToken: Stop);
        var prices = await stream.ResponseStream.ReadAllAsync(Stop).ToListAsync(Stop);

        Assert.Equal([BtcPerp], prices.Select(price => price.Instrument));
        Assert.Equal(LiveAsSent, _gateway.Credential("SubscribeToPrices"));
    }

    [Fact]
    public async Task Metadata_given_to_a_call_goes_with_the_credential()
    {
        var mine = new Metadata { { "x-trace", "abc" } };
        await _client
            .Account(Live)
            .ListWalletsAsync(new(), mine, DateTime.UtcNow.AddSeconds(30), Stop);

        Assert.Equal("abc", _gateway.Metadata["ListWallets"].GetValue("x-trace"));
        Assert.Equal(LiveAsSent, _gateway.Credential("ListWallets"));
        // The caller can use the same metadata for another account, so the credential is not left
        // in it.
        Assert.Equal(["x-trace"], mine.Select(entry => entry.Key));
    }

    [Fact]
    public void A_call_that_blocks_carries_the_credential_too()
    {
        var wallets = _client.Account(Live).ListWallets(new(), cancellationToken: Stop);

        Assert.Equal(["USDT"], wallets.Items.Select(wallet => wallet.Asset));
        Assert.Equal(LiveAsSent, _gateway.Credential("ListWallets"));
    }

    [Fact]
    public async Task A_client_over_a_channel_with_interceptors_calls_through_them()
    {
        var calls = _gateway.Channel.Intercept(sent =>
        {
            sent.Add("x-trace", "abc");
            return sent;
        });

        await new GatewayClient(calls)
            .Account(Live)
            .ListWalletsAsync(new(), cancellationToken: Stop);

        Assert.Equal("abc", _gateway.Metadata["ListWallets"].GetValue("x-trace"));
        Assert.Equal(LiveAsSent, _gateway.Credential("ListWallets"));
    }

    [Fact]
    public async Task A_paper_account_is_funded_with_its_key()
    {
        var amount = new AssetValue { Asset = "USDT", Value = "1000" };
        var funded = await _client
            .PaperAccount(Paper)
            .DepositAsync(new DepositRequest { Amount = amount }, cancellationToken: Stop);

        Assert.Equal("1000", funded.Wallet.Total);
        Assert.Equal(PaperAsSent, _gateway.Credential("Deposit"));
    }

    [Fact]
    public void A_credential_that_breaks_the_contracts_rules_is_not_made()
    {
        var notPaper = Assert.Throws<ArgumentException>(() =>
            new PaperApiKeyCredential("bybit-paper", "live-public", "live-secret")
        );
        Assert.Contains("paper_api_key.key", notPaper.Message);
        Assert.DoesNotContain("live-secret", notPaper.Message);

        var noProvider = Assert.Throws<ArgumentException>(() => new ApiKeyCredential("", "k", "s"));
        Assert.Contains("provider_id", noProvider.Message);
        Assert.Throws<ArgumentException>(() => new ApiKeyCredential("bybit", "k", ""));
        Assert.Throws<ArgumentException>(() => new ApiKeyCredential("okx", "k", "s", ""));
    }

    [Fact]
    public void A_credential_with_a_part_missing_says_which()
    {
        string unset = null!;
        Assert.Throws<ArgumentNullException>("key", () =>
            new ApiKeyCredential("bybit", unset, "s")
        );
        Assert.Throws<ArgumentNullException>("secret", () =>
            new PaperApiKeyCredential("bybit-paper", "plxp_abc", unset)
        );
    }

    [Fact]
    public void A_credential_is_printed_without_its_secret()
    {
        Assert.Equal("ApiKeyCredential(bybit, live-public, ***)", $"{Live}");
        Assert.Equal("PaperApiKeyCredential(bybit-paper, plxp_abc, ***)", $"{Paper}");
    }

    [Fact]
    public void Two_credentials_are_equal_when_every_part_is()
    {
        Assert.Equal(Live, new ApiKeyCredential("bybit", "live-public", "live-secret"));
        Assert.Equal(
            Live.GetHashCode(),
            new ApiKeyCredential("bybit", "live-public", "live-secret").GetHashCode()
        );
        Assert.NotEqual(Live, new ApiKeyCredential("bybit", "live-public", "another"));
        Assert.NotEqual(
            Live,
            new ApiKeyCredential("bybit", "live-public", "live-secret", "sesame")
        );
        Assert.False(Live.Equals(Paper));
    }

    [Fact]
    public async Task The_error_of_a_failed_call_is_read_from_its_status()
    {
        var request = new ListMarketsRequest { HostId = "nowhere" };
        var failed = await Assert.ThrowsAsync<RpcException>(async () =>
            await _client.Hosts.ListMarketsAsync(request, cancellationToken: Stop)
        );

        Assert.Equal(StatusCode.NotFound, failed.StatusCode);
        var error = failed.GetErrorDetail()!;
        Assert.Equal(ErrorCodes.NotFound, error.Code);
        Assert.Equal("No host nowhere", error.Message);
    }

    [Fact]
    public async Task A_failure_whose_status_carries_no_error_has_none()
    {
        var request = new Execution.Hosts.V1.GetMarketRequest
        {
            HostId = "bybit",
            Instrument = BtcPerp,
        };
        var failed = await Assert.ThrowsAsync<RpcException>(async () =>
            await _client.Hosts.GetMarketAsync(request, cancellationToken: Stop)
        );

        Assert.Equal(StatusCode.Unavailable, failed.StatusCode);
        Assert.Null(failed.GetErrorDetail());
    }

    [Fact]
    public async Task A_request_that_breaks_the_contracts_rules_is_refused_here()
    {
        var account = _client.Account(Live);

        using var call = account.SubmitOrderAsync(OrderWithoutReduceOnly, cancellationToken: Stop);
        var refused = await Assert.ThrowsAsync<RpcException>(async () => await call);

        AssertRefused(refused, "order.reduce_only");
        Assert.Equal("order.reduce_only: value is required", refused.Status.Detail);
        Assert.Equal(
            ["value is required"],
            refused.GetErrorDetail()!.Issues.Select(issue => issue.Message)
        );
        Assert.Equal(StatusCode.InvalidArgument, call.GetStatus().StatusCode);
        Assert.Empty(await call.ResponseHeadersAsync);
        Assert.Equal(refused.Trailers, call.GetTrailers());

        AssertRefused(
            Assert.Throws<RpcException>(() =>
                account.SubmitOrder(OrderWithoutReduceOnly, cancellationToken: Stop)
            ),
            "order.reduce_only"
        );
        Assert.Empty(_gateway.Submitted);
    }

    [Fact]
    public async Task A_request_that_needs_no_credential_is_held_to_the_rules_too()
    {
        var refused = await Assert.ThrowsAsync<RpcException>(async () =>
            await _client.Hosts.ListMarketsAsync(new(), cancellationToken: Stop)
        );

        AssertRefused(refused, "host_id");
        Assert.DoesNotContain("ListMarkets", _gateway.Metadata.Keys);
    }

    [Fact]
    public async Task The_asset_catalogue_is_asked_with_no_credential_and_held_to_the_rules()
    {
        var found = await _client.Assets.FindAssetAsync(
            new FindAssetRequest { HostId = "bybit", Name = "RAYDIUM" },
            cancellationToken: Stop
        );
        Assert.Equal("RAY", found.Asset.Id);
        Assert.Null(_gateway.Credential("FindAsset"));

        var refused = await Assert.ThrowsAsync<RpcException>(async () =>
            await _client.Assets.FindNameAsync(
                new FindNameRequest { HostId = "bybit", AssetId = "RAY" },
                cancellationToken: Stop
            )
        );
        AssertRefused(refused, "type");
    }

    [Fact]
    public async Task A_stream_that_names_no_market_is_refused_here()
    {
        var request = new SubscribeToPricesRequest { VenueId = "bybit", Kind = PriceKind.Mark };

        using var stream = _client.Venues.SubscribeToPrices(request, cancellationToken: Stop);
        var refused = await Assert.ThrowsAsync<RpcException>(() =>
            stream.ResponseStream.MoveNext(Stop)
        );

        AssertRefused(refused, "instruments");
        Assert.Equal(StatusCode.InvalidArgument, stream.GetStatus().StatusCode);
        Assert.DoesNotContain("SubscribeToPrices", _gateway.Metadata.Keys);
    }

    private static void AssertRefused(RpcException refused, string path)
    {
        Assert.Equal(StatusCode.InvalidArgument, refused.StatusCode);
        var error = refused.GetErrorDetail()!;
        Assert.Equal(ErrorCodes.ValidationFailed, error.Code);
        Assert.Equal([path], error.Issues.Select(issue => issue.Path));
    }
}
