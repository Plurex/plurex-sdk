/**
 * First calls to a gateway: list its hosts and venues, and read the error of a call that fails.
 *
 * Start a gateway first. This example needs no API key, because listing hosts and venues needs none.
 *
 *     npm install @plurex/sdk
 *     node first-calls.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import { createGrpcTransport, ErrorCodes, errorDetail, GatewayClient } from "@plurex/sdk";
import type { Host } from "@plurex/sdk/execution/hosts/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";

// The gateway runs on your own machine and does not use TLS there, so the address starts with http.
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));

// A host is an exchange or a broker that holds accounts and executes their orders.
// A list comes in pages. A page that is not the last has a cursor. Ask again with that cursor for the next page,
// until a page has none.
const hosts: Host[] = [];
let page = await gateway.hosts.listHosts({});
hosts.push(...page.items);
while (page.nextCursor) {
  page = await gateway.hosts.listHosts({ cursor: page.nextCursor });
  hosts.push(...page.items);
}

console.log("Hosts:");
for (const host of hosts) {
  // A provider is the company or service an API key is held with.
  // providerId names the provider whose API keys work on this host.
  console.log(`  ${host.id} (takes the API keys of ${host.providerId})`);
}

// A venue is where a market trades and its price forms. You read market data from it.
console.log("Venues:");
for (const venue of (await gateway.venues.listVenues({})).items) {
  console.log(`  ${venue.id}`);
}

// A call that fails throws ConnectError. The gateway puts an error in it, with a code your program can act on and a
// message for a person to read.
try {
  await gateway.hosts.getMarket({
    hostId: "bybit",
    instrument: { base: "NOSUCHCOIN", quote: "USDT", type: { case: "spot", value: {} } },
  });
} catch (failed) {
  const error = errorDetail(failed);
  // No error came with the failure, for example because the gateway is not running.
  if (!error) throw failed;
  console.log(`Reading NOSUCHCOIN-USDT on bybit failed: ${error.code}: ${error.message}`);
  if (error.code === ErrorCodes.NOT_FOUND) {
    console.log("The host has no such market.");
  }
}
