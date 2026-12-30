/**
 * Connect to a gateway that serves TLS, trusting the certificate chain it was given.
 *
 * Start a gateway that serves TLS at gateway.internal.example:7070, and put its certificate chain in tls/chain.pem. This
 * example needs no API key, because listing hosts needs none.
 *
 *     npm install @plurex/sdk
 *     node tls.ts
 *
 * To call a gateway that serves in plaintext instead, set PLUREX_GATEWAY to its address.
 */

import assert from "node:assert/strict";
// region setup
import { readFileSync } from "node:fs";
import { createGrpcTransport, GatewayClient } from "@plurex/sdk";

// endregion
// PLUREX_GATEWAY is set where the examples are checked, to call a gateway instead.
const plaintext = process.env.PLUREX_GATEWAY;

function overTls() {
  // region setup
  const transport = createGrpcTransport({
    baseUrl: "https://gateway.internal.example:7070",
    nodeOptions: { ca: readFileSync("tls/chain.pem") },
  });
  // endregion
  return transport;
}

const transport = plaintext ? createGrpcTransport({ baseUrl: `http://${plaintext}` }) : overTls();
assert((await new GatewayClient(transport).hosts.listHosts({})).items.length > 0);
