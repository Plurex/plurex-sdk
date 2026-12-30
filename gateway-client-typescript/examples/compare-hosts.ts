/**
 * Compare a paper host with the host it models: their capabilities, and one market's order rules and settings.
 *
 * Start a gateway that has the paper plugin and the plugin of the exchange that the paper host bybit-paper models. This
 * example needs no API key, because reading hosts and markets needs none.
 *
 *     npm install @plurex/sdk
 *     node compare-hosts.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import { create, createGrpcTransport, GatewayClient, toJson } from "@plurex/sdk";
import { InstrumentSchema } from "@plurex/sdk/common/v1";
import { HostCapabilitiesSchema, HostSchema, MarketSchema } from "@plurex/sdk/execution/hosts/v1";

/** A message's JSON as dotted field names and their values. A field that is false or absent is left out. */
function flat(value: unknown, name = ""): Map<string, string> {
  if (Array.isArray(value)) return new Map([[name, JSON.stringify([...value].sort())]]);
  if (typeof value !== "object" || value === null) return new Map([[name, String(value)]]);
  return new Map(
    Object.entries(value).flatMap(([field, inner]) => [
      ...flat(inner, name ? `${name}.${field}` : field),
    ]),
  );
}

/** The fields two messages differ in, with the value of each. */
function differences(onPaper: unknown, onModel: unknown): Map<string, (string | undefined)[]> {
  const [a, b] = [flat(onPaper), flat(onModel)];
  const names = [...new Set([...a.keys(), ...b.keys()])].sort();
  return new Map(
    names
      .filter((name) => a.get(name) !== b.get(name))
      .map((name) => [name, [a.get(name), b.get(name)]]),
  );
}

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

// region compare
const hosts = new Map((await gateway.hosts.listHosts({})).items.map((host) => [host.id, host]));

const paper = hosts.get("bybit-paper");
const model = paper?.kind.case === "paper" ? hosts.get(paper.kind.value.modelHostId) : undefined;
if (!paper?.capabilities || !model?.capabilities) throw new Error("The gateway lacks a host");

console.log("Capabilities");
const capabilities = differences(
  toJson(HostCapabilitiesSchema, paper.capabilities),
  toJson(HostCapabilitiesSchema, model.capabilities),
);
for (const [name, [onPaper, onModel]] of capabilities) {
  console.log(`  ${name}: paper=${onPaper} model=${onModel}`);
}

const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});
const paperMarket = await gateway.hosts.getMarket({ hostId: paper.id, instrument: btcPerp });
const modelMarket = await gateway.hosts.getMarket({ hostId: model.id, instrument: btcPerp });
if (!paperMarket.market || !modelMarket.market) throw new Error("A host lacks the market");

console.log("Order rules and settings");
const rules = differences(
  toJson(MarketSchema, paperMarket.market),
  toJson(MarketSchema, modelMarket.market),
);
for (const [name, [onPaper, onModel]] of rules) {
  console.log(`  ${name}: paper=${onPaper} model=${onModel}`);
}
// endregion

// Two hosts differ at least in their IDs, and a market differs from another market.
const inHosts = differences(toJson(HostSchema, paper), toJson(HostSchema, model));
assert.deepEqual(inHosts.get("id"), ["bybit-paper", model.id]);
const spot = await gateway.hosts.getMarket({
  hostId: model.id,
  instrument: { base: "BTC", quote: "USDT", type: { case: "spot", value: {} } },
});
assert(spot.market);
const inMarkets = differences(
  toJson(MarketSchema, modelMarket.market),
  toJson(MarketSchema, spot.market),
);
assert(inMarkets.has("symbol"));
