/**
 * The conventions of the contract, each on a real message: optional fields, enums, variants, decimals, times and paging.
 *
 * Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper. It reads the account and
 * places no order.
 *
 *     npm install @plurex/sdk decimal.js
 *     node conventions.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import {
  create,
  createGrpcTransport,
  GatewayClient,
  PaperApiKeyCredential,
  timestampDate,
} from "@plurex/sdk";
import { InstrumentSchema } from "@plurex/sdk/common/v1";
import { GetOrderRequestSchema, type Order, OrderState } from "@plurex/sdk/execution/hosts/v1";
import { Decimal } from "decimal.js";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));

const credential = new PaperApiKeyCredential(
  "bybit-paper",
  process.env.PLUREX_PAPER_KEY,
  process.env.PLUREX_PAPER_SECRET,
);
const account = gateway.account(credential);
const btcSpot = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "spot", value: {} },
});
// endregion

const closed = await account.listClosedOrders({
  query: { case: "byInstrument", value: { instrument: btcSpot } },
});
for (const order of closed.items) {
  // region optional
  if (order.averagePrice !== undefined) {
    const average = new Decimal(order.averagePrice);
    console.log(order.id, "traded at", average.toString());
  }
  // endregion

  // region enums
  if (order.state === OrderState.FILLED) {
    console.log(order.id, "is filled");
  } else if (order.state !== OrderState.PENDING && order.state !== OrderState.LIVE) {
    console.log(order.id, "is closed, or in a state this client does not know");
  }
  // endregion
}

const orders = new Map<string, Order>();
let first: string | undefined;
for await (const { message } of account.subscribeToOrders({})) {
  // region variants
  switch (message.case) {
    case "reset":
      orders.clear();
      for (const order of message.value.orders) orders.set(order.id, order);
      break;
    case "update":
      if (message.value.order) orders.set(message.value.order.id, message.value.order);
      break;
    default: // a variant this client does not know
  }
  // endregion
  first = message.case;
  break; // leaving the loop closes the stream
}
assert.equal(first, "reset"); // a stream of orders starts with a reset

// region request-variant
const request = create(GetOrderRequestSchema, {
  query: { case: "byClientOrderId", value: { clientOrderId: "my-order-1" } },
});
// endregion
assert.equal(request.query.case, "byClientOrderId");

await account.listOpenOrders({ query: { case: "global", value: {} } });

const fills = await account.listFills({
  query: { case: "byInstrument", value: { instrument: btcSpot } },
});
for (const fill of fills.items) {
  // region decimals
  const notional = new Decimal(fill.price).times(fill.size);
  // endregion
  const executedAt = fill.executedAt && timestampDate(fill.executedAt);
  console.log(fill.orderId, "traded", notional.toString(), "at", executedAt);
}

// region paging
let cursor: string | undefined;
do {
  const page = await gateway.hosts.listMarkets({ hostId: "bybit", cursor });
  for (const market of page.items) {
    console.log(market.symbol);
  }
  cursor = page.nextCursor;
} while (cursor);
// endregion
