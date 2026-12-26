// Connect to a gateway that serves TLS, trusting the certificate chain it was given.
//
// Start a gateway that serves TLS at gateway.internal.example:7070, and put its certificate chain
// in tls/chain.pem. This example needs no API key, because listing hosts needs none.
//
//     dotnet run Tls.cs
//
// To call a gateway that serves without encryption instead, set PLUREX_GATEWAY to its address.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using System.Net.Security;
using System.Security.Cryptography.X509Certificates;
using Grpc.Net.Client;
using Plurex;
using Plurex.Execution.Hosts.V1;

GrpcChannel channel;

// endregion

// Set where the examples are checked, to call a gateway instead.
if (Environment.GetEnvironmentVariable("PLUREX_GATEWAY") is { } address)
{
    channel = GrpcChannel.ForAddress($"http://{address}");
}
else
{
    // region setup

    var trusted = new X509ChainPolicy { TrustMode = X509ChainTrustMode.CustomRootTrust };
    trusted.CustomTrustStore.ImportFromPemFile("tls/chain.pem");
    trusted.RevocationMode = X509RevocationMode.NoCheck; // a chain of your own publishes no list

    var handler = new SocketsHttpHandler
    {
        SslOptions = new SslClientAuthenticationOptions { CertificateChainPolicy = trusted },
    };
    channel = GrpcChannel.ForAddress(
        "https://gateway.internal.example:7070",
        new GrpcChannelOptions { HttpHandler = handler, DisposeHttpClient = true }
    );
    // endregion
}

var hosts = await new GatewayClient(channel).Hosts.ListHostsAsync(new ListHostsRequest());
Debug.Assert(hosts.Items.Count > 0);
channel.Dispose();
