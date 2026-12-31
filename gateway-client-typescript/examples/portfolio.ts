/**
 * Read an account: its balances, positions, margin and history, and set its leverage and position mode in one market.
 *
 * Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds. The
 * program buys a little of one market and sells it again, so that the account has something to read.
 *
 *     npm install @plurex/sdk decimal.js
 *     node portfolio.ts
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
  timestampFromDate,
} from "@plurex/sdk";
import { InstrumentSchema, OrderSide } from "@plurex/sdk/common/v1";
import {
  MarketOrderTif,
  type Order,
  PositionMode,
  TransactionType,
} from "@plurex/sdk/execution/hosts/v1";
import { Decimal } from "decimal.js";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));

// The credential names the provider and holds the key. The key decides which account a call is for.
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

/** Trades two contracts of the market at once, and answers with the order. */
async function marketOrder(side: OrderSide, reduceOnly: boolean): Promise<Order> {
  const { order } = await account.submitOrder({
    order: {
      instrument: btcPerp,
      side,
      reduceOnly,
      type: {
        case: "market",
        value: {
          sizing: { sizing: { case: "size", value: "2" } },
          timeInForce: MarketOrderTif.IOC,
        },
      },
    },
  });
  assert(order);
  return order;
}

// A position to read.
const bought = await marketOrder(OrderSide.BUY, false);

// region paging
/** Every item of a paged listing. */
async function* pages<T>(call: (cursor?: string) => Promise<{ items: T[]; nextCursor?: string }>) {
  let cursor: string | undefined;
  do {
    const page = await call(cursor);
    yield* page.items;
    cursor = page.nextCursor;
  } while (cursor);
}
// endregion

const assets: string[] = [];
// region wallets
for await (const wallet of pages((cursor) => account.listWallets({ cursor }))) {
  console.log(wallet.asset, wallet.total, wallet.available);
  // endregion
  assets.push(wallet.asset);
  // region wallets
}
// endregion
assert(assets.includes("USDT"));

const held: (string | undefined)[] = [];
// region positions
for await (const position of pages((cursor) => account.listOpenPositions({ cursor }))) {
  const { instrument, longSide, shortSide } = position;
  if (longSide) console.log(instrument?.base, instrument?.quote, "long", longSide.size);
  if (shortSide) console.log(instrument?.base, instrument?.quote, "short", shortSide.size);
  // endregion
  held.push(longSide?.size);
  // region positions
}
// endregion
assert.deepEqual(held, ["2"]);

// region margin
for await (const group of pages((cursor) => account.listMarginStates({ cursor }))) {
  console.log(group.marginGroupId, group.collateralValue, group.initialMargin, group.valueAsset);
  if (group.maintenanceMarginUsage !== undefined) {
    console.log("  maintenance margin usage", group.maintenanceMarginUsage);
  }
}
// endregion

// region market-state
const state = (await account.getMarketState({ instrument: btcPerp })).state?.state;
if (state?.case === "derivative") {
  const collateral = state.value.collateral;
  console.log("can open with", collateral?.available, collateral?.valueAsset);
} else if (state?.case === "spot") {
  const { base, quote } = state.value;
  console.log("holds", base?.available, "base and", quote?.available, "quote");
}
// endregion
assert(state?.case === "derivative" && state.value.position?.longSide?.size === "2");

// Close the position first, because a host can refuse to change a market's settings while one is open.
const sold = await marketOrder(OrderSide.SELL, true);
assert.equal((await account.listOpenPositions({})).items.length, 0);

// region leverage-and-position-mode
const { leverageSetting } = await account.setMarketLeverage({
  instrument: btcPerp,
  leverage: "5",
});
const leverage = leverageSetting?.setting;
if (leverage?.case === "enabled") {
  console.log("leverage", leverage.value.leverage);
}

const { mode } = await account.setMarketPositionMode({
  instrument: btcPerp,
  mode: PositionMode.NETTING,
});
// endregion
assert(leverage?.case === "enabled" && leverage.value.leverage === "5");
assert.equal(mode, PositionMode.NETTING);

// region closed-orders
const after = timestampFromDate(new Date(Date.now() - 65 * 60 * 1000));
const since = { case: "byInstrumentAfter", value: { instrument: btcPerp, after } } as const;
const closed = new Map<string, Order>();
for await (const order of pages((cursor) => account.listClosedOrders({ query: since, cursor }))) {
  closed.set(order.id, order);
}
// endregion
assert.deepEqual(new Set(closed.keys()), new Set([bought.id, sold.id]));

// region fills
const ofOrder = { case: "byOrderId", value: { orderId: "1234" } } as const;
for await (const fill of pages((cursor) => account.listFills({ query: ofOrder, cursor }))) {
  const fees = fill.fees.map((fee) => `${fee.value} ${fee.asset}`);
  console.log(fill.price, fill.size, fees);
}
// endregion
const ofTheBuy = await account.listFills({
  query: { case: "byOrderId", value: { orderId: bought.id } },
});
assert.deepEqual(
  ofTheBuy.items.map((fill) => fill.size),
  ["2"],
);

// region every-fill
const everyFill = { case: "global", value: {} } as const;
// endregion
const filled = new Set<string>();
for await (const fill of pages((cursor) => account.listFills({ query: everyFill, cursor }))) {
  filled.add(fill.orderId);
}
assert([...closed.keys()].every((id) => filled.has(id)));

// region transactions
const fees = new Map<string, Decimal>();
for await (const posting of pages((cursor) => account.listTransactions({ cursor }))) {
  if (posting.type === TransactionType.TRADING_FEE && posting.amount) {
    const { asset, value } = posting.amount;
    fees.set(asset, (fees.get(asset) ?? new Decimal(0)).plus(value));
  }
}
// endregion
assert(fees.get("USDT")?.isNegative());
console.log("fees", fees.get("USDT")?.toString());
