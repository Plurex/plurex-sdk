/**
 * From paper to live: the address, the host ID and the credential are all that a program changes.
 *
 * Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The paper account is on the paper host bybit-paper. It
 * reads both accounts and places no order.
 *
 *     npm install @plurex/sdk
 *     node paper-to-live.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import {
  type AccountCredential,
  ApiKeyCredential,
  createGrpcTransport,
  GatewayClient,
  PaperApiKeyCredential,
} from "@plurex/sdk";

// endregion

/** Reads a market of the host and the account's wallets, as a program does on either host. */
async function read(baseUrl: string, hostId: string, credential: AccountCredential) {
  const gateway = new GatewayClient(createGrpcTransport({ baseUrl }));
  await gateway.hosts.getMarket({
    hostId,
    instrument: { base: "BTC", quote: "USDT", type: { case: "perp", value: {} } },
  });
  return (await gateway.account(credential).listWallets({})).items;
}

const throughGateway = `http://${process.env.PLUREX_GATEWAY ?? "localhost:7070"}`;

{
  // region swap
  // Paper
  const transport = createGrpcTransport({ baseUrl: "https://app.plurex.io" });
  const hostId = "bybit-paper";
  const credential = new PaperApiKeyCredential(
    "bybit-paper",
    process.env.PLUREX_PAPER_KEY,
    process.env.PLUREX_PAPER_SECRET,
  );
  // endregion

  // A transport connects at its first call, so nothing is sent to Plurex Cloud. The paper account is read through the
  // gateway, which is the other address the page gives for it.
  assert(transport);
  assert((await read(throughGateway, hostId, credential)).length > 0);
}

{
  const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
  // region swap

  // Live
  const transport = createGrpcTransport({ baseUrl: `http://${address}` });
  const hostId = "bybit";
  const credential = new ApiKeyCredential(
    "bybit",
    process.env.BYBIT_API_KEY,
    process.env.BYBIT_API_SECRET,
  );
  // endregion

  assert(transport);
  assert((await read(throughGateway, hostId, credential)).length > 0);
}
