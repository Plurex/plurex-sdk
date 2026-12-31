// The client's parts, one after another: a first call, a credential on a call, the error of a call
// that fails, and an order submitted to a paper account.
//
// Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the
// environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
// PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper. It
// submits one order to the paper account, and cancels it if the host accepts it.
//
//     dotnet run Clients.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*

// region setup
using System.Diagnostics;
using Grpc.Core;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// endregion

// region first-call
foreach (var host in (await gateway.Hosts.ListHostsAsync(new ListHostsRequest())).Items)
    Console.WriteLine(host.Id);

// endregion

// region credential
var credential = new ApiKeyCredential(
    "bybit",
    Environment.GetEnvironmentVariable("BYBIT_API_KEY")!,
    Environment.GetEnvironmentVariable("BYBIT_API_SECRET")!
);

var account = gateway.Account(credential);
foreach (var wallet in (await account.ListWalletsAsync(new ListWalletsRequest())).Items)
    Console.WriteLine($"{wallet.Asset} {wallet.Available}");

// endregion

string? found = null;

// region read-error
try
{
    await gateway.Hosts.GetMarketAsync(
        new GetMarketRequest
        {
            HostId = "bybit",
            Instrument = new Instrument
            {
                Base = "NOSUCHCOIN",
                Quote = "USDT",
                Spot = new Instrument.Types.Spot(),
            },
        }
    );
}
catch (RpcException failed)
{
    var error = failed.GetErrorDetail();
    if (error?.Code != ErrorCodes.NotFound)
        throw;
    Console.WriteLine(error.Message);
    // endregion
    found = error.Code;
    // region read-error
}

// endregion
Debug.Assert(found == ErrorCodes.NotFound);

Order? submitted = null;

// region submit-order
var paper = new PaperApiKeyCredential(
    "bybit-paper",
    Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
    Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
);
var paperAccount = gateway.Account(paper);

var newOrder = new NewOrder
{
    Instrument = new Instrument
    {
        Base = "BTC",
        Quote = "USDT",
        Perp = new Instrument.Types.Perp(),
    },
    Side = OrderSide.Buy,
    ReduceOnly = false,
    Limit = new NewOrder.Types.Limit
    {
        Size = "0.001",
        Price = "50000",
        TimeInForce = LimitOrderTif.Gtc,
        PostOnly = false,
    },
};
try
{
    var order = (
        await paperAccount.SubmitOrderAsync(new SubmitOrderRequest { Order = newOrder })
    ).Order;
    Console.WriteLine($"{order.Id} {order.State}");
    // endregion
    submitted = order;
    // region submit-order
}
catch (RpcException refused)
{
    var error = refused.GetErrorDetail();
    switch (error?.Code)
    {
        case ErrorCodes.ValidationFailed:
            foreach (var issue in error.Issues)
                Console.WriteLine($"{issue.Path}: {issue.Message}");
            break;
        case ErrorCodes.InsufficientFunds:
            Console.WriteLine("the account cannot fund the order");
            break;
        default:
            Console.WriteLine($"refused: {refused.StatusCode} {refused.Status.Detail}");
            break;
    }
}

// endregion

if (submitted is not null)
    await paperAccount.CancelOrderAsync(
        new CancelOrderRequest
        {
            ById = new CancelOrderRequest.Types.ById { OrderId = submitted.Id },
        }
    );
