// Do what only a paper account can: add and remove its simulated funds, and choose and read its
// fees. Then set its leverage in one market, as on any account.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-
// paper, and its key was made with Trading, Funding and Settings.
//
//     dotnet run PaperAccount.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using System.Globalization;
using Grpc.Net.Client;
using Plurex;
using Plurex.Common.V1;
using Plurex.Execution.Hosts.V1;
using Plurex.Paper.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// The credential names the paper host's provider and holds the paper API key. It is all that says
// which account a call is for.
var credential = new PaperApiKeyCredential(
    "bybit-paper",
    Environment.GetEnvironmentVariable("PLUREX_PAPER_KEY")!,
    Environment.GetEnvironmentVariable("PLUREX_PAPER_SECRET")!
);
var paper = gateway.PaperAccount(credential); // the calls only a paper account has
var account = gateway.Account(credential); // the calls every account has
var btcPerp = new Instrument
{
    Base = "BTC",
    Quote = "USDT",
    Perp = new Instrument.Types.Perp(),
};

// endregion

static decimal Parse(string text) =>
    decimal.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture);

// region fund
var deposit = await paper.DepositAsync(
    new DepositRequest
    {
        Amount = new AssetValue { Asset = "USDT", Value = "10000" },
    }
);
var wallet = deposit.Wallet;
Console.WriteLine($"{wallet.Asset} {wallet.Total} {wallet.Available}");

var withdrawal = await paper.WithdrawAsync(
    new WithdrawRequest
    {
        Amount = new AssetValue { Asset = "USDT", Value = "2500" },
    }
);

// endregion
Debug.Assert(Parse(deposit.Wallet.Total) - Parse(withdrawal.Wallet.Total) == 2500);

var startedOn = (await paper.GetFeeSettingsAsync(new GetFeeSettingsRequest()))
    .FeeSettings
    .SelectedTier;

// region fee-tier
var settings = (await paper.GetFeeSettingsAsync(new GetFeeSettingsRequest())).FeeSettings;
foreach (var tier in settings.Tiers)
{
    var selected = tier.Id == settings.SelectedTier ? "*" : " ";
    var defaults = tier.DefaultRates;
    Console.WriteLine(
        $"{selected} {tier.Id} {tier.Name} {defaults.MakerPercent} {defaults.TakerPercent}"
    );
}

settings = (await paper.SetFeeTierAsync(new SetFeeTierRequest { Tier = 2 })).FeeSettings;

// endregion
Debug.Assert(settings.SelectedTier == 2);

// The account goes back to the tier it was on.
await paper.SetFeeTierAsync(new SetFeeTierRequest { Tier = startedOn });

// region fee-rates
var rates = (await paper.GetFeeRatesAsync(new GetFeeRatesRequest { Instrument = btcPerp })).Rates;
Console.WriteLine($"{rates.MakerPercent} {rates.TakerPercent} {rates.FractionDigits}");

// endregion

// region leverage
var setting = (
    await account.SetMarketLeverageAsync(
        new SetMarketLeverageRequest { Instrument = btcPerp, Leverage = "10" }
    )
).LeverageSetting;
Console.WriteLine(setting.Enabled.Leverage);

// endregion
Debug.Assert(setting.Enabled.Leverage == "10");
