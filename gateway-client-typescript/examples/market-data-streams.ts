/**
 * Follow a venue's trades and candles, then keep an order book from its stream.
 *
 * It runs until it is stopped: it keeps the book for as long as it is left to, and opens the stream again when it ends.
 *
 * Start a gateway that has a venue's plugin first. This example needs no API key, because the venue bybit takes none.
 *
 *     npm install @plurex/sdk decimal.js
 *     node market-data-streams.ts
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
  timestampDate,
} from "@plurex/sdk";
import { InstrumentSchema } from "@plurex/sdk/common/v1";
import {
  type Candle,
  CandleInterval,
  type OrderBookLevel,
  PriceKind,
  type Trade,
} from "@plurex/sdk/execution/venues/v1";
import { Decimal } from "decimal.js";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});
const at = { venueId: "bybit", instruments: [btcPerp] };
// endregion

// The page shows the order book first. It is last here, because it never ends: each of the two streams before it is
// left once it has had an update.

// region trades
let recent: Trade[] = []; // the market's recent trades, oldest first

for await (const { message } of gateway.venues.subscribeToTrades(at)) {
  if (message.case === "reset") {
    recent = message.value.trades; // the recent trades: they replace what was held
  } else if (message.case === "update") {
    const held = new Set(recent.map((trade) => trade.id)); // new trades: add each one not already held
    recent.push(...message.value.trades.filter((trade) => !trade.id || !held.has(trade.id)));
  }
  // endregion
  if (message.case === "update") break;
  // region trades
}
// endregion
const ids = recent.map((trade) => trade.id);
assert(ids.length > 1 && new Set(ids).size === ids.length);
console.log("trades", recent.length);

// region candles
let candles: Candle[] = []; // oldest first: the last is the one now forming
const startOf = (candle?: Candle) => candle?.startAt && timestampDate(candle.startAt).getTime();

const candleStream = gateway.venues.subscribeToCandles({
  ...at,
  priceKind: PriceKind.TRADED,
  interval: CandleInterval.MINUTE_1, // one of the market's supportedSubscribeIntervals
});
for await (const { message } of candleStream) {
  if (message.case === "reset") {
    candles = message.value.candles; // the recent candles: they replace what was held
  } else if (message.case === "update") {
    for (const candle of message.value.candles) {
      // The candle now forming has changed, or it is complete and this is the next one.
      if (startOf(candles.at(-1)) === startOf(candle)) candles.pop();
      candles.push(candle);
    }
  }
  // endregion
  if (message.case === "update") break;
  // region candles
}
// endregion
const starts = candles.map((candle) => startOf(candle) ?? 0);
assert(starts.length > 0);
assert.deepEqual(
  starts,
  [...new Set(starts)].sort((a, b) => a - b),
);
console.log("candles", candles.length);

const { orderBook } = await gateway.venues.getOrderBookL2({
  venueId: "bybit",
  instrument: btcPerp,
});
assert(orderBook?.receivedAt);
// region behind
const behind = Date.now() - timestampDate(orderBook.receivedAt).getTime(); // milliseconds, by your clock
// endregion
assert(Math.abs(behind) < 60_000);

// region order-book
type Side = Map<string, string>; // price -> total size at that price
const bids: Side = new Map();
const asks: Side = new Map();

function apply(side: Side, levels: OrderBookLevel[]) {
  for (const { price, size } of levels) {
    const key = new Decimal(price).toString(); // one price can be written in more than one way
    if (new Decimal(size).isZero()) side.delete(key);
    else side.set(key, size);
  }
}

// Statuses that opening the stream again does not change.
const FINAL = [Code.InvalidArgument, Code.Unimplemented, Code.Unauthenticated, Code.NotFound];

while (true) {
  try {
    for await (const { message } of gateway.venues.subscribeToOrderBookL2s(at)) {
      if (message.case === undefined) continue;
      if (message.case === "reset") {
        bids.clear(); // the whole book: drop what was held
        asks.clear();
      }
      apply(bids, message.value.bids);
      apply(asks, message.value.asks);
      const bid = bids.size ? Decimal.max(...bids.keys()).toString() : undefined;
      const ask = asks.size ? Decimal.min(...asks.keys()).toString() : undefined;
      console.log(message.case, "bid", bid, "ask", ask);
    }
  } catch (ended) {
    if (FINAL.includes(ConnectError.from(ended).code)) throw ended;
  }
  await sleep(1000); // then open another, which starts with a reset
}
// endregion
