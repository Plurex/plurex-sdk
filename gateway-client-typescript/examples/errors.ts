/**
 * Read the error of a call that fails: its gRPC status, its code and its issues.
 *
 * Start a gateway first. This example needs no API key. The request it makes breaks a rule of the contract, so the gateway
 * refuses it.
 *
 *     npm install @plurex/sdk
 *     node errors.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import {
  Code,
  ConnectError,
  create,
  createGrpcTransport,
  errorDetail,
  GatewayClient,
} from "@plurex/sdk";
import { type ErrorDetail, InstrumentSchema } from "@plurex/sdk/common/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));
// endregion

let read: ErrorDetail | undefined;
// region read-error
const lowercase = create(InstrumentSchema, {
  base: "btc",
  quote: "USDT",
  type: { case: "spot", value: {} },
});
try {
  await gateway.hosts.getMarket({ hostId: "bybit", instrument: lowercase });
} catch (failed) {
  const detail = errorDetail(failed);
  if (!detail) throw failed; // no ErrorDetail: the connection failed, or your own deadline passed
  console.log(Code[ConnectError.from(failed).code], detail.code);
  for (const issue of detail.issues) {
    console.log(issue.path, "-", issue.message);
  }
  // endregion
  read = detail;
  // region read-error
}
// endregion

assert.equal(read?.code, "VALIDATION_FAILED");
assert.deepEqual(
  read.issues.map((issue) => issue.path),
  ["instrument.base"],
);
