/**
 * Build instruments, find a host's markets by instrument, and read what a size means.
 *
 * Start a gateway first. This example needs no API key, because reading a host's markets needs none.
 *
 *     npm install @plurex/sdk
 *     node instruments.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import { create, createGrpcTransport, GatewayClient } from "@plurex/sdk";
import { ContractType, InstrumentSchema, InstrumentType } from "@plurex/sdk/common/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

// region build
const usdt = { base: "BTC", quote: "USDT" };
const usd = { base: "BTC", quote: "USD" };
const expiry = "2027-03-26";

const spot = create(InstrumentSchema, { ...usdt, type: { case: "spot", value: {} } });
const perp = create(InstrumentSchema, { ...usdt, type: { case: "perp", value: {} } });
const inversePerp = create(InstrumentSchema, { ...usd, type: { case: "perpInv", value: {} } });
const future = create(InstrumentSchema, { ...usdt, type: { case: "future", value: { expiry } } });
const inverseFuture = create(InstrumentSchema, {
  ...usd,
  type: { case: "futureInv", value: { expiry } },
});
// endregion

// region type
const kind = perp.type.case; // "perp"
// endregion
assert.equal(kind, "perp");
assert.deepEqual(
  [spot, inversePerp, future, inverseFuture].map((each) => each.type.case),
  ["spot", "perpInv", "future", "futureInv"],
);

// region find
const page = await gateway.hosts.listMarkets({
  hostId: "bybit",
  quote: "USDT",
  types: [InstrumentType.PERP],
});
for (const market of page.items) {
  console.log(market.instrument?.base, market.instrument?.quote, market.symbol);
}
// endregion
assert.deepEqual(
  page.items.map((market) => market.instrument),
  [perp],
);

// region contract-details
const { market } = await gateway.hosts.getMarket({ hostId: "bybit", instrument: inversePerp });
const details = market?.contractDetails;
if (details) {
  console.log(
    ContractType[details.contractType],
    details.contractSize,
    details.contractSizeAsset,
    "settles in",
    details.settlementAsset,
  );
}
// endregion
assert.equal(details?.contractType, ContractType.INVERSE);
