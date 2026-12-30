/**
 * Do what only a paper account can: add and remove its simulated funds, and choose and read its fees. Then set its leverage in
 * one market, as on any account.
 *
 * Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
 * PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper, and its key was
 * made with Trading, Funding and Settings.
 *
 *     npm install @plurex/sdk
 *     node paper-account.ts
 *
 * It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
 */

import assert from "node:assert/strict";
// region setup
import { create, createGrpcTransport, GatewayClient, PaperApiKeyCredential } from "@plurex/sdk";
import { InstrumentSchema } from "@plurex/sdk/common/v1";

const address = process.env.PLUREX_GATEWAY ?? "localhost:7070";
const gateway = new GatewayClient(createGrpcTransport({ baseUrl: `http://${address}` }));

// The credential names the paper host's provider and holds the paper API key. It is all that says which account a call
// is for.
const credential = new PaperApiKeyCredential(
  "bybit-paper",
  process.env.PLUREX_PAPER_KEY,
  process.env.PLUREX_PAPER_SECRET,
);
const paper = gateway.paperAccount(credential); // the calls only a paper account has
const account = gateway.account(credential); // the calls every account has
const btcPerp = create(InstrumentSchema, {
  base: "BTC",
  quote: "USDT",
  type: { case: "perp", value: {} },
});
// endregion

// region fund
const deposit = await paper.deposit({ amount: { asset: "USDT", value: "10000" } });
console.log(deposit.wallet?.asset, deposit.wallet?.total, deposit.wallet?.available);

const withdrawal = await paper.withdraw({ amount: { asset: "USDT", value: "2500" } });
// endregion
assert.equal(Number(deposit.wallet?.total) - Number(withdrawal.wallet?.total), 2500);

const startedOn = (await paper.getFeeSettings({})).feeSettings?.selectedTier;

// region fee-tier
const { feeSettings: settings } = await paper.getFeeSettings({});
for (const { id, name, defaultRates } of settings?.tiers ?? []) {
  const selected = id === settings?.selectedTier ? "*" : " ";
  console.log(selected, id, name, defaultRates?.makerPercent, defaultRates?.takerPercent);
}

const { feeSettings: changed } = await paper.setFeeTier({ tier: 2 });
// endregion
assert.equal(changed?.selectedTier, 2);
// The account goes back to the tier it was on.
await paper.setFeeTier({ tier: startedOn });

// region fee-rates
const { rates } = await paper.getFeeRates({ instrument: btcPerp });
console.log(rates?.makerPercent, rates?.takerPercent, rates?.fractionDigits);
// endregion

// region leverage
const { leverageSetting } = await account.setMarketLeverage({
  instrument: btcPerp,
  leverage: "10",
});
const leverage = leverageSetting?.setting;
if (leverage?.case === "enabled") {
  console.log(leverage.value.leverage);
}
// endregion
assert(leverage?.case === "enabled" && leverage.value.leverage === "10");
