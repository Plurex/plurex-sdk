/**
 * Follow an account's orders and the postings to its balances on its two streams, reconciling with a read when a stream
 * opens. It runs until it is stopped.
 *
 * Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds. The
 * program places one small market order, so that both streams have something to report.
 *
 *     npm install @plurex/sdk
 *     node account-streams.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

// region setup
import { setTimeout as sleep } from "node:timers/promises";
import {
  Code,
  ConnectError,
  createGrpcTransport,
  GatewayClient,
  PaperApiKeyCredential,
} from "@plurex/sdk";
import { OrderSide } from "@plurex/sdk/common/v1";
import {
  MarketOrderTif,
  type Order,
  OrderState,
  type Transaction,
} from "@plurex/sdk/execution/hosts/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));

// The credential names the provider and holds the key. The key decides which account a call is for. You give it to a
// stream once, when you open the stream.
const credential = new PaperApiKeyCredential(
  "bybit-paper",
  process.env.PLUREX_PAPER_KEY,
  process.env.PLUREX_PAPER_SECRET,
);
const account = gateway.account(credential);
// endregion

// region orders
const OPEN = [OrderState.PENDING, OrderState.LIVE];
// With one of these statuses, opening the stream again does not help.
const FINAL = [Code.Unauthenticated, Code.PermissionDenied, Code.Unimplemented, Code.NotFound];
const openOrders = new Map<string, Order>();
const toRead = new Set<string>(); // the IDs of orders that closed while no stream was open

async function readClosed(orderId: string) {
  try {
    const { order } = await account.getOrder({ query: { case: "byId", value: { orderId } } });
    toRead.delete(orderId);
    console.log("while away", orderId, order && OrderState[order.state]);
  } catch (failed) {
    // The other orders are still followed. This one is read again at the next reset, unless the host does not have it.
    const { code } = ConnectError.from(failed);
    console.log("could not read", orderId, Code[code]);
    if (code === Code.NotFound) toRead.delete(orderId);
  }
}

async function followOrders() {
  while (true) {
    try {
      for await (const { message } of account.subscribeToOrders({})) {
        if (message.case === "reset") {
          for (const id of openOrders.keys()) toRead.add(id);
          openOrders.clear();
          for (const order of message.value.orders) {
            openOrders.set(order.id, order);
            toRead.delete(order.id);
          }
          for (const id of [...toRead]) await readClosed(id);
        } else if (message.case === "update" && message.value.order) {
          const { order, change } = message.value;
          if (OPEN.includes(order.state)) openOrders.set(order.id, order);
          else openOrders.delete(order.id);
          console.log(change?.change.case, order.id, OrderState[order.state]);
        }
      }
    } catch (ended) {
      if (FINAL.includes(ConnectError.from(ended).code)) throw ended;
    }
    await sleep(1000);
  }
}
// endregion

// region transactions
const seen = new Set<string>(); // the IDs of the postings applied

function apply(posting: Transaction) {
  if (seen.has(posting.id)) return;
  seen.add(posting.id);
  console.log(posting.id, posting.amount?.value, posting.amount?.asset);
}

async function followTransactions() {
  for await (const { message } of account.subscribeToTransactions({})) {
    if (message.case === "opened") {
      let cursor: string | undefined;
      do {
        const page = await account.listTransactions({ cursor });
        page.items.forEach(apply);
        cursor = page.nextCursor;
      } while (cursor);
    } else if (message.case === "transaction") {
      apply(message.value);
    }
  }
}
// endregion

/** Buys a little of one market at once: an order for one stream, and its fee for the other. */
async function trade() {
  await sleep(2000); // both streams have had time to open
  await account.submitOrder({
    order: {
      instrument: { base: "BTC", quote: "USDT", type: { case: "perp", value: {} } },
      side: OrderSide.BUY,
      reduceOnly: false,
      type: {
        case: "market",
        value: {
          sizing: { sizing: { case: "size", value: "2" } },
          timeInForce: MarketOrderTif.IOC,
        },
      },
    },
  });
}

await Promise.all([followOrders(), followTransactions(), trade()]);
