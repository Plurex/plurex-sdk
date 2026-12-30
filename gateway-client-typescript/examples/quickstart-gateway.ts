/**
 * The gateway quickstart: list a gateway's hosts and venues, read an order book with no key, then call an exchange account and
 * a paper account.
 *
 * Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper.
 *
 *     npm install @plurex/sdk
 *     node quickstart-gateway.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import {
  ApiKeyCredential,
  create,
  createGrpcTransport,
  GatewayClient,
  PaperApiKeyCredential,
} from "@plurex/sdk";
import { InstrumentSchema } from "@plurex/sdk/common/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

// region list
for (const host of (await gateway.hosts.listHosts({})).items) {
  console.log("host", host.id, "provider", host.providerId, "venues", host.venueIds);
}

for (const venue of (await gateway.venues.listVenues({})).items) {
  console.log("venue", venue.id, "takes a credential:", venue.credential !== undefined);
}
// endregion

// region order-book
const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});

const { orderBook: book } = await gateway.venues.getOrderBookL2({
  venueId: "bybit",
  instrument: btcPerp,
});
console.log("best bid", book?.bids[0]?.price, "best ask", book?.asks[0]?.price);
// endregion

// region account
const bybit = new ApiKeyCredential(
  "bybit",
  process.env.BYBIT_API_KEY,
  process.env.BYBIT_API_SECRET,
);
const account = gateway.account(bybit);

for (const wallet of (await account.listWallets({})).items) {
  console.log(wallet.asset, wallet.total, wallet.available);
}
// endregion

// region paper
const paper = new PaperApiKeyCredential(
  "bybit-paper",
  process.env.PLUREX_PAPER_KEY,
  process.env.PLUREX_PAPER_SECRET,
);
const wallets = (await gateway.account(paper).listWallets({})).items;
// endregion

assert(wallets.length > 0);
