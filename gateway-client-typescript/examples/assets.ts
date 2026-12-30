/**
 * Find which asset a host's name stands for, and the name another host uses for that asset.
 *
 * A host gives every asset under its own name. Start a gateway that has the asset catalogue's plugin first: the image `-all`
 * holds it. This example needs no API key.
 *
 *     npm install @plurex/sdk
 *     node assets.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import { createGrpcTransport, GatewayClient } from "@plurex/sdk";
import { InstrumentType } from "@plurex/sdk/common/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

// region find-asset
// Bybit calls Raydium RAYDIUM. The catalogue's identifier for it is RAY.
const { asset } = await gateway.assets.findAsset({ hostId: "bybit", name: "RAYDIUM" });
console.log(asset?.id);
// endregion
assert.equal(asset?.id, "RAY");

// region find-name
// The name another host uses for the same asset, in a perpetual.
const { name } = await gateway.assets.findName({
  hostId: "bybit-paper",
  assetId: asset?.id,
  type: InstrumentType.PERP,
});
if (name !== undefined) {
  console.log(name);
}
// endregion
assert.equal(name, "RAYDIUM");

// region no-asset
// 1000PEPE is a unit that a perpetual is quoted in, so the catalogue has no asset for it.
const unit = await gateway.assets.findAsset({ hostId: "bybit", name: "1000PEPE" });
if (!unit.asset) {
  console.log("1000PEPE has no asset");
}
// endregion
assert.equal(unit.asset, undefined);
