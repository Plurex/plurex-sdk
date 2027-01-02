/** The client against a gateway that is faked here: a gRPC server in this process, on loopback. */

import assert from "node:assert/strict";
import { once } from "node:events";
import { existsSync, readFileSync } from "node:fs";
import { createServer, type Http2Server, type ServerHttp2Session } from "node:http2";
import type { AddressInfo } from "node:net";
import { after, before, beforeEach, test } from "node:test";
import { inspect } from "node:util";
import { fromBinary } from "@bufbuild/protobuf";
import { decodeBinaryHeader, type HandlerContext } from "@connectrpc/connect";
import { connectNodeAdapter } from "@connectrpc/connect-node";
import {
  ApiKeyCredential,
  Code,
  ConnectError,
  CREDENTIAL_METADATA_KEY,
  create,
  createGrpcTransport,
  ErrorCodes,
  errorDetail,
  GatewayClient,
} from "@plurex/sdk";
import { AssetCategory, AssetService } from "@plurex/sdk/assets/v1";
import {
  type Credential,
  CredentialSchema,
  ErrorDetailSchema,
  InstrumentSchema,
} from "@plurex/sdk/common/v1";
import { AccountService, HostService } from "@plurex/sdk/execution/hosts/v1";
import { PriceKind, VenueService } from "@plurex/sdk/execution/venues/v1";
import { PaperAccountService } from "@plurex/sdk/paper/v1";

const LIVE = new ApiKeyCredential("bybit", "live-public", "live-secret");
const PAPER = new ApiKeyCredential("bybit-paper", "plxp_abc", "paper-secret");
const BTC_PERP = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});

/** What the fake gateway was asked: each call's metadata, by method. */
const asked = new Map<string, Headers>();

/** The credential a call arrived with; undefined where it carried none. */
function credentialOf(method: string): Credential | undefined {
  const sent = asked.get(method)?.get(CREDENTIAL_METADATA_KEY);
  return sent ? fromBinary(CredentialSchema, decodeBinaryHeader(sent)) : undefined;
}

const keyOf = (method: string) => credentialOf(method)?.credential;

function note(context: HandlerContext) {
  asked.set(context.method.name, context.requestHeader);
}

let server: Http2Server;
const sessions = new Set<ServerHttp2Session>();
let client: GatewayClient;

before(async () => {
  server = createServer(
    connectNodeAdapter({
      connect: false,
      grpcWeb: false,
      routes(router) {
        router.service(HostService, {
          listHosts(_, context) {
            note(context);
            return { items: [{ id: "bybit" }] };
          },
          listMarkets({ hostId }) {
            // A refusal as a gateway makes one: the error in the details of the status.
            const value = {
              code: "NOT_FOUND",
              message: `No host ${hostId}`,
              retryAfter: { seconds: 9n },
              instruments: [BTC_PERP],
            };
            throw new ConnectError(value.message, Code.NotFound, undefined, [
              { desc: ErrorDetailSchema, value },
            ]);
          },
          getMarket() {
            // A failure with no error in its status, as a proxy or the network makes one.
            throw new ConnectError("connection lost", Code.Unavailable);
          },
        });
        router.service(AccountService, {
          listWallets(_, context) {
            note(context);
            return {
              items: [{ id: "wallet-usdt", asset: "USDT", total: "100", available: "100" }],
            };
          },
        });
        router.service(VenueService, {
          listVenues(_, context) {
            note(context);
            return {};
          },
          listFundingPeriods() {
            const settlementPriceKind = PriceKind.MARK;
            return { items: [{ rate: "0.0001", settlementPrice: "50010", settlementPriceKind }] };
          },
          async *subscribeToPrices(request, context) {
            note(context);
            assert.equal(request.venueId, "bybit");
            const [instrument] = request.instruments;
            yield instrument ? { instrument } : {};
          },
        });
        router.service(AssetService, {
          findAsset(_, context) {
            note(context);
            return { asset: { id: "RAY", category: AssetCategory.CRYPTO } };
          },
        });
        router.service(PaperAccountService, {
          deposit({ amount }, context) {
            note(context);
            const total = amount?.value ?? "";
            return {
              wallet: { id: "wallet-usdt", asset: amount?.asset ?? "", total, available: total },
            };
          },
        });
      },
    }),
  );
  server.on("session", (session) => sessions.add(session));
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const { port } = server.address() as AddressInfo;
  client = new GatewayClient(createGrpcTransport({ baseUrl: `http://127.0.0.1:${port}` }));
});

after(() => {
  // The client keeps its connection open for the next call, and a server closes only when its connections have.
  for (const session of sessions) session.destroy();
  server.close();
});
beforeEach(() => asked.clear());

test("an account call carries its credential in the metadata", async () => {
  const wallets = await client.account(PAPER).listWallets({});

  assert.deepEqual(
    wallets.items.map((wallet) => [wallet.id, wallet.asset]),
    [["wallet-usdt", "USDT"]],
  );
  const sent = credentialOf("ListWallets");
  assert.equal(sent?.providerId, "bybit-paper");
  assert(sent.credential.case === "apiKey");
  assert.equal(sent.credential.value.key, "plxp_abc");
  assert.equal(sent.credential.value.secret, "paper-secret");
});

test("each account is called with its own credential", async () => {
  const onPaper = client.account(PAPER);
  const onLive = client.account(LIVE);

  await onLive.listWallets({});
  assert.equal(credentialOf("ListWallets")?.providerId, "bybit");
  await onPaper.listWallets({});
  assert.equal(credentialOf("ListWallets")?.providerId, "bybit-paper");
});

test("a key's passphrase is sent where it has one, and only there", async () => {
  await client.account(new ApiKeyCredential("okx", "key", "secret", "sesame")).listWallets({});
  const sent = keyOf("ListWallets");
  assert(sent?.case === "apiKey");
  assert.equal(sent.value.passphrase, "sesame");

  await client.account(LIVE).listWallets({});
  const without = keyOf("ListWallets");
  assert(without?.case === "apiKey");
  assert.equal(without.value.passphrase, undefined);
});

test("a call that is not an account's carries no credential", async () => {
  await client.account(LIVE).listWallets({});
  await client.hosts.listHosts({});
  await client.assets.findAsset({ hostId: "bybit", name: "RAYDIUM" });

  assert(asked.has("ListHosts") && asked.has("FindAsset"));
  assert.equal(credentialOf("ListHosts"), undefined);
  assert.equal(credentialOf("FindAsset"), undefined);
});

test("a venue is called without a credential, or with the one it takes", async () => {
  await client.venues.listVenues({});
  assert(asked.has("ListVenues"));
  assert.equal(credentialOf("ListVenues"), undefined);

  await client.venue("bybit").listVenues({});
  assert.equal(credentialOf("ListVenues"), undefined);

  await client.venue("bybit", LIVE).listVenues({});
  assert.equal(credentialOf("ListVenues")?.providerId, "bybit");
});

test("a venue's client refuses a request that names another venue", async () => {
  const refused = {
    code: Code.InvalidArgument,
    rawMessage: "The request names the venue valr, not bybit",
  };
  await assert.rejects(client.venue("bybit").listMarkets({ venueId: "valr" }), refused);
  await assert.rejects(async () => {
    for await (const _ of client.venue("bybit").subscribeToPrices({ venueId: "valr" }));
  }, refused);
});

test("a stream carries its credential", async () => {
  const seen = [];
  const request = { instruments: [BTC_PERP], kind: PriceKind.MARK };
  for await (const price of client.venue("bybit", LIVE).subscribeToPrices(request)) {
    seen.push(price.instrument);
  }

  assert.deepEqual(seen, [BTC_PERP]);
  assert.equal(credentialOf("SubscribeToPrices")?.providerId, "bybit");
});

test("a coin named in another script is sent and read", async () => {
  const instrument = {
    base: "币安人生",
    quote: "USDT",
    type: { case: "spot", value: {} },
  } as const;
  const request = { venueId: "bybit", instruments: [instrument], kind: PriceKind.TRADED };
  for await (const price of client.venues.subscribeToPrices(request)) {
    assert.equal(price.instrument?.base, "币安人生");
  }
  assert(asked.has("SubscribeToPrices"));
});

test("metadata given to a call goes with the credential, and is not changed", async () => {
  const headers = new Headers({ "x-trace": "abc" });
  await client.account(LIVE).listWallets({}, { headers, timeoutMs: 5000 });

  assert.equal(asked.get("ListWallets")?.get("x-trace"), "abc");
  assert.equal(credentialOf("ListWallets")?.providerId, "bybit");
  assert.equal(headers.has(CREDENTIAL_METADATA_KEY), false);
});

test("a paper account is funded with its key", async () => {
  const funded = await client
    .paperAccount(PAPER)
    .deposit({ amount: { asset: "USDT", value: "1000" } });

  assert.equal(funded.wallet?.total, "1000");
  assert.equal(credentialOf("Deposit")?.providerId, "bybit-paper");
});

test("the error of a failed call is read from its status", async () => {
  await assert.rejects(client.hosts.listMarkets({ hostId: "nowhere" }), (failed) => {
    assert.equal(ConnectError.from(failed).code, Code.NotFound);
    assert.equal(errorDetail(failed)?.code, ErrorCodes.NOT_FOUND);
    assert.equal(errorDetail(failed)?.message, "No host nowhere");
    assert.equal(errorDetail(failed)?.retryAfter?.seconds, 9n);
    assert.deepEqual(errorDetail(failed)?.instruments, [BTC_PERP]);
    return true;
  });
});

test("a funding period says which kind of price it was settled at", async () => {
  const listed = await client.venues.listFundingPeriods({ venueId: "bybit" });

  assert.equal(listed.items[0]?.settlementPrice, "50010");
  assert.equal(listed.items[0]?.settlementPriceKind, PriceKind.MARK);
});

test("a failure whose status carries no error has none", async () => {
  await assert.rejects(client.hosts.getMarket({ hostId: "bybit" }), (failed) => {
    assert.equal(ConnectError.from(failed).code, Code.Unavailable);
    assert.equal(errorDetail(failed), undefined);
    return true;
  });
  assert.equal(errorDetail(new Error("something else")), undefined);
});

test("a credential never shows its secret", () => {
  const withPassphrase = new ApiKeyCredential("okx", "key", "live-secret", "sesame");
  for (const credential of [LIVE, PAPER, withPassphrase]) {
    const shown = [
      `${credential}`,
      inspect(credential, { showHidden: true, depth: 9 }),
      inspect({ credential }, { customInspect: false, showHidden: true, depth: 9 }),
      JSON.stringify(credential),
    ].join();
    assert(shown.includes(credential.key));
    assert.doesNotMatch(shown, /secret|sesame/);
  }
});

test("a credential with a part missing is refused, and the part is named", () => {
  assert.throws(() => new ApiKeyCredential("bybit", undefined, "secret"), /bybit has no key/);
  assert.throws(() => new ApiKeyCredential("bybit-paper", "plxp_a", ""), /has no secret/);
  assert.throws(() => new ApiKeyCredential("", "key", "secret"), /has no provider/);
  assert.throws(() => new ApiKeyCredential("okx", "key", "secret", ""), /okx has no passphrase/);
});

test("the codes are the ones the contract lists", (context) => {
  const contract = new URL(
    "../../gateway-api/src/main/proto/plurex/common/v1/errors.proto",
    import.meta.url,
  );
  if (!existsSync(contract)) return context.skip("the contract is in the repository, not here");
  const [head = ""] = readFileSync(contract, "utf8").split("message ErrorDetail");
  const listed = [...head.matchAll(/^\/\/ {3}([A-Z][A-Z0-9_]*) /gm)].map((found) => found[1]);

  assert(listed.length > 0);
  assert.deepEqual(Object.keys(ErrorCodes).sort(), listed.sort());
  for (const [name, code] of Object.entries(ErrorCodes)) assert.equal(name, code);
});
