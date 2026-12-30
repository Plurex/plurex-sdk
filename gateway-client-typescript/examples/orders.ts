/**
 * Place, find and cancel orders, and recover when a submit has no clear outcome.
 *
 * Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds.
 *
 *     npm install @plurex/sdk decimal.js
 *     node orders.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import { setTimeout as sleep } from "node:timers/promises";
import {
  Code,
  ConnectError,
  create,
  createGrpcTransport,
  GatewayClient,
  PaperApiKeyCredential,
} from "@plurex/sdk";
import { InstrumentSchema, OrderSide } from "@plurex/sdk/common/v1";
import {
  type GetOrderRequest,
  GetOrderRequestSchema,
  LimitOrderTif,
  MarketOrderTif,
  type NewOrder,
  NewOrderSchema,
  type Order,
  OrderState,
  TriggerCondition,
  TriggerReferencePrice,
} from "@plurex/sdk/execution/hosts/v1";
import { Decimal } from "decimal.js";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));

// The credential names the provider and holds the key. It is all that says which account a call is for.
const credential = new PaperApiKeyCredential(
  "bybit-paper",
  process.env.PLUREX_PAPER_KEY,
  process.env.PLUREX_PAPER_SECRET,
);
const account = gateway.account(credential);
const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});
// endregion

// region rules
const { market } = await gateway.hosts.getMarket({ hostId: "bybit-paper", instrument: btcPerp });
const rules = market?.orderTypes?.limit;
if (market?.status?.status.case !== "open" || !rules?.price || !rules.size) {
  throw new Error("The market takes no limit orders now");
}

const tick = new Decimal(rules.price.increment);
const price = new Decimal("58000.123").toNearest(tick, Decimal.ROUND_DOWN).toFixed(); // an example price, on the tick
const size = rules.size.min ?? rules.size.increment; // the least size, where the host publishes one
const postOnly = rules.options?.supportsPostOnly ?? false;
const takesGtc = rules.options?.supportedTimeInForce.includes(LimitOrderTif.GTC);
// endregion
assert(takesGtc);

// region submit-limit
const { order } = await account.submitOrder({
  order: {
    instrument: btcPerp,
    side: OrderSide.BUY,
    reduceOnly: false,
    clientOrderId: "grid-buy-0041",
    type: {
      case: "limit",
      value: { size, price, timeInForce: LimitOrderTif.GTC, postOnly },
    },
  },
});
console.log(order?.id, order && OrderState[order.state]);
// endregion
assert(order);

// region market-by-notional
const buy250Usdt = create(NewOrderSchema, {
  instrument: { base: "BTC", quote: "USDT", type: { case: "spot", value: {} } },
  side: OrderSide.BUY,
  reduceOnly: false,
  type: {
    case: "market",
    value: {
      sizing: { sizing: { case: "notional", value: "250" } },
      timeInForce: MarketOrderTif.IOC,
    },
  },
});
// endregion

// region trigger-market
const stop = create(NewOrderSchema, {
  instrument: btcPerp,
  side: OrderSide.SELL,
  reduceOnly: true,
  clientOrderId: "stop-0042",
  type: {
    case: "triggerMarket",
    value: {
      sizing: { sizing: { case: "size", value: "0.010" } },
      timeInForce: MarketOrderTif.IOC,
      trigger: {
        price: "64900",
        condition: TriggerCondition.REF_PRICE_LTE,
        reference: TriggerReferencePrice.MARK,
      },
    },
  },
});
// endregion

// region find
const { order: found } = await account.getOrder({
  query: { case: "byClientOrderId", value: { clientOrderId: "grid-buy-0041" } },
});
// endregion
assert.equal(found?.id, order.id);

// region open-orders
const open = await account.listOpenOrders({
  query: { case: "byInstrument", value: { instrument: btcPerp } },
});
for (const openOrder of open.items) {
  console.log(openOrder.id, OrderState[openOrder.state], openOrder.sizeTraded);
}
// endregion

// region cancel
await account.cancelOrder({ command: { case: "byId", value: { orderId: order.id } } });

const { results } = await account.cancelOrders({
  command: {
    case: "byClientOrderIds",
    value: { clientOrderIds: ["grid-buy-0041", "grid-buy-0042"] },
  },
});
for (const { identifier, result } of results) {
  if (result.case === "failed") {
    console.log(identifier, result.value.error?.code);
  }
}

await account.cancelAllOrders({
  command: { case: "byInstrument", value: { instrument: btcPerp } },
});
// endregion

// region submit-and-reconcile
const UNCLEAR = [
  Code.Unavailable, // UNAVAILABLE
  Code.DeadlineExceeded, // UPSTREAM_TIMEOUT, or your own deadline
  Code.Unknown, // UPSTREAM_FAILURE
  Code.Internal, // UNEXPECTED_ERROR
  Code.Canceled, // the call was cut off before its answer
];
const host = (await gateway.hosts.listHosts({})).items.find(({ id }) => id === "bybit-paper");

/** The order may have been placed. Do not submit it again before you know. */
class OutcomeUnknown extends Error {}

/** The request this host takes to find an order by its client order ID. */
function lookup({ instrument, clientOrderId }: NewOrder): GetOrderRequest {
  const can = host?.capabilities?.getOrder;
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
  throw new Error("This host cannot find an order by its client order ID");
}

/**
 * Submits an order that has a client order ID, and answers with the order. A state of REJECTED with a sizeTraded of
 * zero means that it was not placed. A ConnectError means that it was refused.
 */
async function submit(newOrder: NewOrder, looks = 5): Promise<Order | undefined> {
  const request = lookup(newOrder);
  try {
    return (await account.submitOrder({ order: newOrder }, { timeoutMs: 10_000 })).order;
  } catch (failed) {
    if (!UNCLEAR.includes(ConnectError.from(failed).code)) throw failed; // refused: it was not placed
  }
  for (let look = 0; look < looks; look++) {
    await sleep(2 ** look * 1000);
    try {
      return (await account.getOrder(request, { timeoutMs: 10_000 })).order;
    } catch (failed) {
      // Whatever the lookup failed with, it says nothing about the order. Look again.
      console.log("lookup failed:", Code[ConnectError.from(failed).code]);
    }
  }
  throw new OutcomeUnknown(newOrder.clientOrderId);
}
// endregion

// The order types that are only built above are built as the contract has them.
assert.equal(buy250Usdt.type.case, "market");
assert.equal(stop.type.case, "triggerMarket");

const placed = await submit(
  create(NewOrderSchema, {
    instrument: btcPerp,
    side: OrderSide.BUY,
    reduceOnly: false,
    clientOrderId: "grid-buy-0043",
    type: { case: "limit", value: { size, price, timeInForce: LimitOrderTif.GTC, postOnly } },
  }),
);
assert(placed);
console.log("placed", placed.id);
await account.cancelOrder({ command: { case: "byId", value: { orderId: placed.id } } });
