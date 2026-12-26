// From paper to live: the address, the host ID and the credential are all that a program changes.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
// environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper. It
// reads both accounts and places no order.
//
//     dotnet run PaperToLive.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;

// endregion

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";

// Reads a market of the host and the account's wallets, as a program does on either host.
static async Task<int> Read(GrpcChannel channel, string hostId, AccountCredential credential)
{
    var gateway = new GatewayClient(channel);
    var btcPerp = new Instrument
    {
        Base = "BTC",
        Quote = "USDT",
        Perp = new Instrument.Types.Perp(),
    };
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest { HostId = hostId, Instrument = btcPerp }
    );
    return (await gateway.Account(credential).ListWalletsAsync(new ListWalletsRequest()))
        .Items
        .Count;
}

{
    // region swap
    // Paper
    var channel = GrpcChannel.ForAddress("https://app.plurex.io");
    var hostId = "bybit-paper";
    var credential = new PaperApiKeyCredential(
        "bybit-paper",
        Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
        Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
    );
    // endregion

    // A channel connects at its first call, so nothing was sent to Plurex Cloud. The paper account
    // is read through the gateway, which is the other address the page gives for it.
    channel.Dispose();
    using var throughGateway = GrpcChannel.ForAddress($"http://{address}");
    Debug.Assert(await Read(throughGateway, hostId, credential) > 0);
}

{
    // region swap

    // Live
    var channel = GrpcChannel.ForAddress("http://localhost:7070");
    var hostId = "bybit";
    var credential = new ApiKeyCredential(
        "bybit",
        Environment.GetEnvironmentVariable("BYBIT_API_KEY")!,
        Environment.GetEnvironmentVariable("BYBIT_API_SECRET")!
    );
    // endregion

    channel.Dispose();
    using var toGateway = GrpcChannel.ForAddress($"http://{address}");
    Debug.Assert(await Read(toGateway, hostId, credential) > 0);
}
