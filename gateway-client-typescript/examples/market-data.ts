/**
 * Read a venue's markets, and their books, prices, funding and candles.
 *
 * Start a gateway that has a venue's plugin first. This example needs no API key, because the venue bybit takes none.
 *
 *     npm install @plurex/sdk decimal.js
 *     node market-data.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import {
  create,
  createGrpcTransport,
  GatewayClient,
  timestampDate,
  timestampFromDate,
} from "@plurex/sdk";
import { InstrumentSchema, InstrumentType } from "@plurex/sdk/common/v1";
import { CandleInterval, DataSource, PriceKind } from "@plurex/sdk/execution/venues/v1";
import { Decimal } from "decimal.js";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

// region venues-and-markets
/** Every item of a paged listing. */
async function* pages<T>(call: (cursor?: string) => Promise<{ items: T[]; nextCursor?: string }>) {
  let cursor: string | undefined;
  do {
    const page = await call(cursor);
    yield* page.items;
    cursor = page.nextCursor;
  } while (cursor);
}

for await (const venue of pages((cursor) => gateway.venues.listVenues({ cursor }))) {
  console.log(
    venue.id,
    venue.streamGroups.map((group) => group.id),
  );
}

const perps = { venueId: "bybit", quote: "USDT", types: [InstrumentType.PERP] };
for await (const market of pages((cursor) => gateway.venues.listMarkets({ ...perps, cursor }))) {
  console.log(market.symbol, market.status?.status.case);
}
// endregion

// region check
const btcSpot = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "spot", value: {} },
});
const { market } = await gateway.venues.getMarket({ venueId: "bybit", instrument: btcSpot });
const data = market?.data;

console.log(data?.orderBookL2?.getSource !== undefined);
console.log(data?.prices?.index !== undefined);
console.log(DataSource[data?.orderBookL1?.subscribeSource ?? DataSource.UNSPECIFIED]);
// endregion
assert.equal(market?.status?.status.case, "trading");

// region reads
const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});
const at = { venueId: "bybit", instrument: btcPerp };

const { orderBook: book } = await gateway.venues.getOrderBookL2(at);
console.log(
  ...["best bid", book?.bids[0]?.price, "best ask", book?.asks[0]?.price],
  ...["levels", book?.bids.length],
);

const { price: mark } = await gateway.venues.getPrice({ ...at, kind: PriceKind.MARK });
if (mark?.price !== undefined && mark.observedAt) {
  console.log("mark", mark.price, "observed", timestampDate(mark.observedAt).toISOString());
}
// endregion
assert(new Decimal(book?.bids[0]?.price ?? "NaN").lessThan(book?.asks[0]?.price ?? "NaN"));
assert(mark?.price !== undefined);

let funded = 0;
// region funding
for await (const venue of pages((cursor) => gateway.venues.listVenues({ cursor }))) {
  const at = { venueId: venue.id, instrument: btcPerp };
  const interval = (await gateway.venues.getMarket(at)).market?.fundingTerms?.interval;
  const { funding } = await gateway.venues.getIndicativeFunding(at);
  if (funding?.rate !== undefined && interval) {
    const seconds = Number(interval.seconds);
    const perDay = new Decimal(funding.rate).times(86400).div(seconds);
    console.log(venue.id, funding.rate, "every", seconds / 3600, "h =", perDay.toString(), "a day");
    // endregion
    funded += 1;
    // region funding
  }
}
// endregion
assert(funded > 0);

// region candles
const before = timestampFromDate(new Date(Date.now() - 60 * 60 * 1000));
const page = await gateway.venues.listCandles({
  venueId: "bybit",
  priceKind: PriceKind.TRADED,
  interval: CandleInterval.HOUR_1,
  query: { case: "byInstrumentBefore", value: { instrument: btcPerp, before } },
});
for (const candle of page.items.slice(0, 3)) {
  const start = candle.startAt && timestampDate(candle.startAt).toISOString();
  console.log(start, candle.open, candle.high, candle.low, candle.close);
}
// endregion
const last = page.items[0]?.endAt;
assert(last && timestampDate(last) <= timestampDate(before));
