/**
 * The paper quickstart: submit a paper order, read it back and cancel it.
 *
 * Put a paper account's API key in the environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper
 * host bybit-paper and has funds.
 *
 *     npm install @plurex/sdk decimal.js
 *     node quickstart-paper.ts
 *
 * It calls Plurex Cloud at app.plurex.io, and needs no gateway. To call a gateway that has the paper plugin instead, set
 * PLUREX_GATEWAY to its address.
 */

import assert from "node:assert/strict";
// region setup
import { create, createGrpcTransport, GatewayClient, PaperApiKeyCredential } from "@plurex/sdk";
import { InstrumentSchema, OrderSide } from "@plurex/sdk/common/v1";
import { LimitOrderTif, OrderState } from "@plurex/sdk/execution/hosts/v1";
import { Decimal } from "decimal.js";

// endregion

function plurexCloud() {
  // region connect
  const transport = createGrpcTransport({ baseUrl: "https://app.plurex.io" });
  // endregion
  return transport;
}

// PLUREX_GATEWAY is set where the examples are checked, to call a gateway instead.
const other = process.env.PLUREX_GATEWAY;
const transport = other ? createGrpcTransport({ baseUrl: `http://${other}` }) : plurexCloud();

// region connect
const client = new GatewayClient(transport);

for (const host of (await client.hosts.listHosts({})).items) {
  console.log(
    host.id,
    "models",
    host.kind.case === "paper" && host.kind.value.modelHostId,
    "provider",
    host.providerId,
  );
}
// endregion

// region rules
const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});

const { market } = await client.hosts.getMarket({ hostId: "bybit-paper", instrument: btcPerp });
const limit = market?.orderTypes?.limit;
if (!limit?.price || !limit.size) throw new Error("The market takes no limit orders");

console.log("status", market?.status?.status.case);
console.log("tick", limit.price.increment);
console.log("size step", limit.size.increment, "min size", limit.size.min);
// endregion
assert.equal(market?.status?.status.case, "open");

// region submit
const credential = new PaperApiKeyCredential(
  "bybit-paper",
  process.env.PLUREX_PAPER_KEY,
  process.env.PLUREX_PAPER_SECRET,
);
const account = client.account(credential);

const tick = new Decimal(limit.price.increment);
const price = new Decimal("50000").toNearest(tick, Decimal.ROUND_DOWN).toFixed();

const { order } = await account.submitOrder({
  order: {
    instrument: btcPerp,
    side: OrderSide.BUY,
    reduceOnly: false,
    type: {
      case: "limit",
      value: {
        size: limit.size.min ?? limit.size.increment,
        price,
        timeInForce: LimitOrderTif.GTC,
        postOnly: false,
      },
    },
  },
});
if (!order) throw new Error("No order came back");

console.log("submitted", order.id, OrderState[order.state]);
// endregion

// region read-and-cancel
const byId = { case: "byId", value: { orderId: order.id } } as const;
const { order: read } = await account.getOrder({ query: byId });
console.log("read", read?.id, read && OrderState[read.state]);

await account.cancelOrder({ command: byId });
// endregion

assert.equal(read?.id, order.id);
const { order: closed } = await account.getOrder({ query: byId });
assert.equal(closed?.state, OrderState.CANCELLED);
