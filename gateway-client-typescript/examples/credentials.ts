/**
 * Build a credential for an exchange account and for a paper account, call an account with one, and choose what each venue is
 * called with.
 *
 * Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. It reads the exchange account and places no order.
 *
 *     npm install @plurex/sdk
 *     node credentials.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import {
  ApiKeyCredential,
  createGrpcTransport,
  GatewayClient,
  PaperApiKeyCredential,
} from "@plurex/sdk";

const live = new ApiKeyCredential("bybit", process.env.BYBIT_API_KEY, process.env.BYBIT_API_SECRET);
const paper = new PaperApiKeyCredential(
  "bybit-paper",
  process.env.PLUREX_PAPER_KEY,
  process.env.PLUREX_PAPER_SECRET,
);

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));

// Every call on this account carries the credential.
const account = gateway.account(live);
const wallets = (await account.listWallets({})).items;
// endregion
assert(wallets.length > 0);
assert((await gateway.account(paper).listWallets({})).items.length > 0);

// region venues
const keys = new Map([["bybit", live]]); // your credentials, by provider

// For each venue you can read, what you make its reads and streams on.
const readable = new Map<string, GatewayClient["venues"]>();
for (const venue of (await gateway.venues.listVenues({})).items) {
  const key = venue.credential && keys.get(venue.credential.providerId);
  if (key) {
    readable.set(venue.id, gateway.venuesWith(key));
  } else if (!venue.credential?.required) {
    readable.set(venue.id, gateway.venues);
  }
  // else: a venue you hold no key for
}
// endregion

const markets = await readable.get("bybit")?.listMarkets({ venueId: "bybit" });
assert(markets && markets.items.length > 0);
// A venue that takes no credential ignores one that is sent.
assert((await gateway.venuesWith(live).listMarkets({ venueId: "bybit" })).items.length > 0);
