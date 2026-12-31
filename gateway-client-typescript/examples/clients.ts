/**
 * The client's parts, one after another: a first call, a credential on a call, the error of a call that fails, and an order
 * submitted to a paper account.
 *
 * Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper. It
 * submits one order to the paper account, and cancels it if the host accepts it.
 *
 *     npm install @plurex/sdk
 *     node clients.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import {
  ApiKeyCredential,
  ConnectError,
  createGrpcTransport,
  ErrorCodes,
  errorDetail,
  GatewayClient,
  PaperApiKeyCredential,
} from "@plurex/sdk";
import { OrderSide } from "@plurex/sdk/common/v1";
import { LimitOrderTif, OrderState } from "@plurex/sdk/execution/hosts/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

// region first-call
for (const host of (await gateway.hosts.listHosts({})).items) {
  console.log(host.id);
}
// endregion

// region credential
const credential = new ApiKeyCredential(
  "bybit",
  process.env.BYBIT_API_KEY,
  process.env.BYBIT_API_SECRET,
);

const account = gateway.account(credential);
for (const wallet of (await account.listWallets({})).items) {
  console.log(wallet.asset, wallet.available);
}
// endregion

let found: string | undefined;
// region read-error
try {
  await gateway.hosts.getMarket({
    hostId: "bybit",
    instrument: { base: "NOSUCHCOIN", quote: "USDT", type: { case: "spot", value: {} } },
  });
} catch (failed) {
  const error = errorDetail(failed);
  if (error?.code !== ErrorCodes.NOT_FOUND) throw failed;
  console.log(error.message);
  // endregion
  found = error.code;
  // region read-error
}
// endregion
assert.equal(found, ErrorCodes.NOT_FOUND);

let placed: string | undefined;
// region submit-order
const paper = new PaperApiKeyCredential(
  "bybit-paper",
  process.env.PLUREX_PAPER_KEY,
  process.env.PLUREX_PAPER_SECRET,
);
const paperAccount = gateway.account(paper);

try {
  const { order } = await paperAccount.submitOrder({
    order: {
      instrument: { base: "BTC", quote: "USDT", type: { case: "perp", value: {} } },
      side: OrderSide.BUY,
      reduceOnly: false,
      type: {
        case: "limit",
        value: {
          size: "0.001",
          price: "50000",
          timeInForce: LimitOrderTif.GTC,
          postOnly: false,
        },
      },
    },
  });
  console.log(order?.id, order && OrderState[order.state]);
  // endregion
  placed = order?.id;
  // region submit-order
} catch (refused) {
  const error = errorDetail(refused);
  switch (error?.code) {
    case ErrorCodes.VALIDATION_FAILED:
      for (const issue of error.issues) console.log(`${issue.path}: ${issue.message}`);
      break;
    case ErrorCodes.INSUFFICIENT_FUNDS:
      console.log("the account cannot fund the order");
      break;
    default:
      console.log("refused:", ConnectError.from(refused).message);
  }
}
// endregion

if (placed) {
  await paperAccount.cancelOrder({ command: { case: "byId", value: { orderId: placed } } });
}
