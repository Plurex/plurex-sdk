// Find which asset a host's name stands for, and the name another host uses for that asset.
//
// A host gives every asset under its own name. Start a gateway that has the asset catalogue's
// plugin first: the image `-all` holds it. This example needs no API key.
//
//     dotnet run Assets.cs
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
#:package Plurex@*
#:property PublishAot=false

// region setup
using System.Diagnostics;
using Grpc.Net.Client;
using Plurex;
using Plurex.Assets.V1;
using Plurex.Common.V1;

var address = Environment.GetEnvironmentVariable("PLUREX_GATEWAY") ?? "localhost:7070";
using var channel = GrpcChannel.ForAddress($"http://{address}");
var gateway = new GatewayClient(channel);

// endregion

// region find-asset
// Bybit calls Raydium RAYDIUM. The catalogue's identifier for it is RAY.
var found = await gateway.Assets.FindAssetAsync(
    new FindAssetRequest { HostId = "bybit", Name = "RAYDIUM" }
);
var asset = found.Asset;
Console.WriteLine(asset.Id);

// endregion
Debug.Assert(asset.Id == "RAY");

// region find-name
// The name another host uses for the same asset, in a perpetual.
var answer = await gateway.Assets.FindNameAsync(
    new FindNameRequest
    {
        HostId = "bybit-paper",
        AssetId = asset.Id,
        Type = InstrumentType.Perp,
    }
);
if (answer.HasName)
    Console.WriteLine(answer.Name);

// endregion
Debug.Assert(answer.Name == "RAYDIUM");

// region no-asset
// 1000PEPE is a unit that a perpetual is quoted in, so the catalogue has no asset for it.
var unit = await gateway.Assets.FindAssetAsync(
    new FindAssetRequest { HostId = "bybit", Name = "1000PEPE" }
);
if (unit.Asset is null)
    Console.WriteLine("1000PEPE has no asset");

// endregion
Debug.Assert(unit.Asset is null);
