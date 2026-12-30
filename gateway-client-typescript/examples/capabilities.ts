/**
 * Read what a host, its market and the market's venue declare, and branch on it.
 *
 * Start a gateway that has a host's plugin and its venue's first. This example needs no API key, because reading capabilities
 * needs none.
 *
 *     npm install @plurex/sdk
 *     node capabilities.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import { create, createGrpcTransport, GatewayClient } from "@plurex/sdk";
import { type Instrument, InstrumentSchema } from "@plurex/sdk/common/v1";
import {
  type GetOrderRequest,
  GetOrderRequestSchema,
  type Host,
} from "@plurex/sdk/execution/hosts/v1";
import { DataSource } from "@plurex/sdk/execution/venues/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

const first = (await gateway.hosts.listHosts({})).items[0];
{
  const host = first;
  // region branch
  if (host?.id === "bybit") {
    // never: this breaks on the next exchange
  }
  if (host?.capabilities?.getOrder?.supportsByClientOrderId) {
    // read, then branch
  }
  // endregion
}

// region find-by-client-order-id
/** The request this host takes for a client order ID, or undefined where it takes none. */
function findByClientOrderId(
  host: Host,
  instrument: Instrument,
  clientOrderId: string,
): GetOrderRequest | undefined {
  const can = host.capabilities?.getOrder;
  if (can?.supportsByClientOrderId) {
    return create(GetOrderRequestSchema, {
      query: { case: "byClientOrderId", value: { clientOrderId } },
    });
  }
  if (can?.supportsByClientOrderIdForInstrument) {
    return create(GetOrderRequestSchema, {
      query: { case: "byClientOrderIdForInstrument", value: { instrument, clientOrderId } },
    });
  }
  return undefined;
}
// endregion

// region market-and-venue
const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});
const host = (await gateway.hosts.listHosts({})).items[0];

const { market } = await gateway.hosts.getMarket({ hostId: host?.id, instrument: btcPerp });

const types = market?.orderTypes;
const postOnly = types?.limit?.options?.supportsPostOnly;
const hasMarketOrders = types?.market !== undefined;
const canSetLeverage =
  host?.capabilities?.supportsSetMarketLeverage &&
  market?.settingSpecs?.leverage?.setEffectScope !== undefined;
const alwaysListsUntraded = market?.untradedClosedOrdersListed?.listed.case === "always";

const { market: venueMarket } = await gateway.venues.getMarket({
  venueId: market?.venueId,
  instrument: btcPerp,
});

const data = venueMarket?.data;
const topOfBook = data?.orderBookL1?.subscribeSource; // undefined where it has no stream
const madeByTheGateway = topOfBook === DataSource.EMULATED;
const hasMarkPrice = data?.prices?.mark?.getSource !== undefined;
// endregion

// What the gateway's first host, its BTC perpetual and that market's venue declare.
assert(host);
assert.equal(findByClientOrderId(host, btcPerp, "grid-buy-0041")?.query.case, "byClientOrderId");
assert(postOnly && hasMarketOrders && canSetLeverage && alwaysListsUntraded);
assert(topOfBook !== undefined && !madeByTheGateway && hasMarkPrice);
