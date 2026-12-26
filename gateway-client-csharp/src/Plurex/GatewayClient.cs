using Grpc.Core;
using Grpc.Core.Interceptors;
using Plurex.Assets.V1;
using Plurex.Execution.Hosts.V1;
using Plurex.Execution.Venues.V1;
using Plurex.Paper.V1;

namespace Plurex;

/// <summary>
/// A client of one gateway, or of Plurex Cloud, over a channel that you own and dispose of. Plurex
/// Cloud serves the same contract for its paper hosts.
/// </summary>
/// <remarks>
/// <para>Reading the hosts and their markets needs no credential. You read a venue's market data
/// through <see cref="Venues"/>, or through <see cref="VenuesWith"/> if the venue takes a
/// credential. You read and trade an account through <see cref="Account"/>, with its credential,
/// which you keep: neither this client nor a gateway stores one. You fund a paper account, and
/// choose its fees, through <see cref="PaperAccount"/>. You find which asset a host's name stands
/// for, and what another host calls that asset, through <see cref="Assets"/>.</para>
/// <para>Before a request is sent, it is checked against the rules written in the contract: one
/// that breaks a rule fails with <see cref="StatusCode.InvalidArgument"/> and is never sent to the
/// gateway.</para>
/// </remarks>
public sealed class GatewayClient
{
    /// <summary>
    /// The metadata entry a credential is sent in, as a serialized
    /// <c>plurex.common.v1.Credential</c>.
    /// </summary>
    public const string CredentialMetadataKey = "plurex-credential-bin";

    private readonly CallInvoker _calls;

    /// <summary>A client over <paramref name="channel"/>, such as a <c>GrpcChannel</c>.</summary>
    public GatewayClient(ChannelBase channel)
        : this(channel.CreateCallInvoker()) { }

    /// <summary>
    /// A client over a channel that has interceptors of your own, as <c>channel.Intercept(...)</c>
    /// returns. They see each call as it is sent, its credential included.
    /// </summary>
    public GatewayClient(CallInvoker calls)
    {
        _calls = calls;
        Hosts = new HostService.HostServiceClient(Checked());
        Venues = new VenueService.VenueServiceClient(Checked());
        Assets = new AssetService.AssetServiceClient(Checked());
    }

    /// <summary>The hosts the gateway trades on, and their markets.</summary>
    public HostService.HostServiceClient Hosts { get; }

    /// <summary>
    /// The venues the gateway reads, their markets, and what each venue reports about them, for the
    /// venues that take no credential or do not require one.
    /// </summary>
    public VenueService.VenueServiceClient Venues { get; }

    /// <summary>
    /// The asset catalogue: which asset a host's name stands for, and the name another host uses
    /// for the same asset. A host gives every asset under its own name, so use this where your
    /// program works across hosts. It needs no credential. A gateway serves it when it has the
    /// asset catalogue's plugin, which the image <c>-all</c> holds; where it is not served, each
    /// call fails with <see cref="StatusCode.Unimplemented"/>.
    /// </summary>
    public AssetService.AssetServiceClient Assets { get; }

    /// <summary>
    /// The same as <see cref="Venues"/>, with <paramref name="credential"/> carried on every call.
    /// A venue says which provider's key it takes, and the credential names that provider. A venue
    /// that takes none ignores it.
    /// </summary>
    public VenueService.VenueServiceClient VenuesWith(AccountCredential credential) =>
        new(Checked(credential));

    /// <summary>
    /// The account that <paramref name="credential"/> is the key to, on the host of the provider it
    /// names. Every call on what this returns carries the credential in its metadata, never in a
    /// message.
    /// </summary>
    public AccountService.AccountServiceClient Account(AccountCredential credential) =>
        new(Checked(credential));

    /// <summary>
    /// The calls only a paper account has, for the account that <paramref name="credential"/> is
    /// the key to: adding and removing its simulated funds, and choosing the fees it is charged.
    /// The type of <paramref name="credential"/> stops an exchange's key from being sent here.
    /// </summary>
    public PaperAccountService.PaperAccountServiceClient PaperAccount(
        PaperApiKeyCredential credential
    ) => new(Checked(credential));

    private CallInvoker Checked(AccountCredential? credential = null)
    {
        return _calls.Intercept(new CheckedCalls(credential));
    }
}
