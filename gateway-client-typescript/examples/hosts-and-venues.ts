/**
 * Find the venue a host's market trades on, and read both statuses.
 *
 * Start a gateway that has a host's plugin and its venue's first. This example needs no API key, because reading hosts,
 * venues and their markets needs none.
 *
 *     npm install @plurex/sdk
 *     node hosts-and-venues.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import { create, createGrpcTransport, GatewayClient } from "@plurex/sdk";
import { InstrumentSchema } from "@plurex/sdk/common/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

// region venue-of-market
const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});

// The host's market: how it is traded, and the venue it trades on.
const { market: hostMarket } = await gateway.hosts.getMarket({
  hostId: "bybit",
  instrument: btcPerp,
});

// The same instrument on that venue, which is where you read its market data.
const { market: venueMarket } = await gateway.venues.getMarket({
  venueId: hostMarket?.venueId,
  instrument: btcPerp,
});
// endregion
assert.deepEqual(venueMarket?.instrument, hostMarket?.instrument);

// region statuses
const takesOrders = hostMarket?.status?.status.case === "open";
const isTrading = venueMarket?.status?.status.case === "trading";
// endregion
assert(takesOrders && isTrading);
