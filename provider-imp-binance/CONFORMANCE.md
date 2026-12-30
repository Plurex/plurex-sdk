# Binance: conformance

The provider plugin for Binance. Its provider, host and venue all have the ID `binance`.

## Conformance status

**Gaps**

- **not run: `demo-futures-host`, `demo-futures-host-trade`, `demo-spot-host`:** 52 checks wait on these slices. They
  need a Demo Trading key, as PLUREX_CONFORMANCE_BINANCE_KEY and _SECRET in conformance.demo.env, with funds in the
  wallets it trades from
  - host, usdm: PORTFOLIO 1, SETTINGS 4, ORDERS 18
  - host, coinm: PORTFOLIO 1, SETTINGS 4, ORDERS 18
  - host: PORTFOLIO 1, ORDERS 1, STREAMS 2, TRANSACTIONS 2

- The list above is printed by the plan. Every gap would be closed by a Demo Trading key. No key is kept in this
  repository: to run these slices, use a key of your own.
- The host on PROD is not a gap. It is an optional confirmation: the host on spot is covered on TEST, and the host on
  the futures is to be covered on DEMO, so nothing has to run on real funds.
- The venue has no gap. Every check that applies has passed: on DEMO for the futures, and on PROD for all three
  components.

## Environments

| ENV | Binance's name for it | Conformance status |
|---|---|---|
| TEST | Spot Test Network | **Verified** for the host on spot, the only component the test network has: both slices passed, 2026-12-03 |
| DEMO | Demo Trading | **Partly verified**: the venue on usdm and coinm passed, 2026-12-03. No host slice has run, for lack of a key |
| PROD | Binance | **Partly verified**: the venue on all components passed, 2026-12-03. The host is an optional confirmation, not run |

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on a separate exchange with its own books, and maybe its own rules.

Components: **split**. Each has its own API surface, and a key may work on one component and not on another.

| Component | What sets it apart | In `PLUREX_PROVIDER_BINANCE_COMPONENTS` |
|---|---|---|
| spot | its own hostnames, account and wallet; the test network's key works on spot only | `spot` |
| usdm | USDⓈ-M futures: its own hostnames (`fapi`), account and wallet | `usdm` |
| coinm | COIN-M futures: its own hostnames (`dapi`), account and wallet | `coinm` |

- The host trades spot and the perpetuals of usdm and coinm.
- usdm and coinm each have an algo order service, with its own endpoints, order IDs and events, which holds the orders
  that wait for a trigger. It is on the same hostnames, account and key, so it is not a component.
- The venue reads those and the dated futures.
- `PLUREX_PROVIDER_BINANCE_ENV` picks the environment: `prod` (the default), `test` or `demo`.
- `PLUREX_PROVIDER_BINANCE_COMPONENTS` names the components, separated by commas. If it is not set, every component the
  environment has is used.
- A component the environment does not have is refused when the plugin is created, and the refusal names the
  components the environment has.
- A slice sets both, so you do not set either when you run a slice.
- Each endpoint below can be set separately, for when Binance moves an environment: `PLUREX_PROVIDER_BINANCE_` followed
  by `SPOT_REST_URL`, `SPOT_STREAM_URL`, `SPOT_WS_API_URL`, `USDM_REST_URL`, `USDM_STREAM_URL`, `COINM_REST_URL` or
  `COINM_STREAM_URL`.

## TEST: the Spot Test Network

- **What it is:** a separate exchange, for spot only. Binance resets it about once a month.
- **Components:** spot.

| Component | REST | Streams |
|---|---|---|
| spot | `https://testnet.binance.vision` | `wss://stream.testnet.binance.vision`, signed socket `wss://ws-api.testnet.binance.vision/ws-api/v3` |

### Get the TEST key

1. Open https://testnet.binance.vision/ and log in with GitHub. Once you are logged in, you generate the key on that
   site. The path of the page where it is generated: not confirmed.
2. Generate an HMAC key, which is what the host signs with. Binance's pages call HMAC keys deprecated and recommend
   Ed25519, which the host does not sign with. The permissions offered there: not confirmed. Nothing can be withdrawn
   from the test network.
3. Funds: every account is given a balance in many assets when it registers, so there is nothing to ask for. Binance
   resets the network about once a month, and keys are kept through a reset.
4. Run ./gradlew :provider-imp-binance:bootstrapConformance, then put the key and its secret in
   conformance.test.env, as PLUREX_CONFORMANCE_BINANCE_SPOT_KEY and PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET.

- The key works on spot only, because the test network has no futures.

## DEMO: Demo Trading

- **What it is:** pretend funds on production's features, limits and filters.
- **Components:** spot, usdm, coinm.
- `testnet.binancefuture.com`, Binance's older futures test network, redirects here.
- Binance's futures pages call these endpoints its testnet. Judged by its funds and its prices, it is DEMO.

| Component | REST | Streams |
|---|---|---|
| spot | `https://demo-api.binance.com` | `wss://demo-stream.binance.com`, signed socket `wss://demo-ws-api.binance.com/ws-api/v3` |
| usdm | `https://demo-fapi.binance.com` | `wss://demo-fstream.binance.com` |
| coinm | `https://demo-dapi.binance.com` | `wss://demo-dstream.binance.com` |

### Get the DEMO key

1. Log in to binance.com, click Binance Demo Trading, and open API Key Management:
   https://demo.binance.com/en/my/settings/api-management. Whether it asks for anything beyond a Binance account: not
   confirmed.
2. The key types and the permissions offered there: not confirmed. The host needs an HMAC key that can read and trade.
   Never give it withdrawal permission.
3. Funds: the host's slices need USDT in the USDⓈ-M wallet and BTC in the COIN-M wallet. Spot's demo balance is reset
   from the UI. How the futures demo wallets are funded or topped up: not confirmed.
4. Run ./gradlew :provider-imp-binance:bootstrapConformance, then put the key and its secret in
   conformance.demo.env, as PLUREX_CONFORMANCE_BINANCE_KEY and PLUREX_CONFORMANCE_BINANCE_SECRET.

- Whether one key works on spot, usdm and coinm together: not confirmed.
- If a component has a key of its own, add PLUREX_CONFORMANCE_BINANCE_SPOT_KEY, _USDM_KEY or _COINM_KEY, with its
  _SECRET. A component's own key is used in place of this one.

## PROD: Binance

- **What it is:** real funds. The last resort.
- **Components:** spot, usdm, coinm.

| Component | REST | Streams |
|---|---|---|
| spot | `https://api.binance.com` | `wss://stream.binance.com:9443`, signed socket `wss://ws-api.binance.com:443/ws-api/v3` |
| usdm | `https://fapi.binance.com` | `wss://fstream.binance.com` |
| coinm | `https://dapi.binance.com` | `wss://dstream.binance.com` |

### Get the PROD key

1. Log in to binance.com with an account kept for testing, and go to [Profile] - [Account] - [API Management], then
   [Create API]. Binance first asks for two-factor authentication, a deposit to the Spot Wallet and a verified identity.
2. Choose a system-generated key, which is HMAC. Tick [Enable Reading], and the trading permission of each component you
   will run; the labels of the trading boxes: not confirmed. Never tick the withdrawal permission. Restrict the key to
   your IP address: an HMAC key without an IP restriction can only read.
3. Funds: small amounts. Spot: at least 5 USDT or USDC. A usdm perpetual: at least 5 of its settlement asset, and
   collateral for the smallest order with a fifth to spare. A coinm perpetual: enough of its coin to do the same. Spot,
   usdm and coinm each have their own wallet.
4. Run ./gradlew :provider-imp-binance:bootstrapConformance, then put the key and its secret in
   conformance.prod.env, as PLUREX_CONFORMANCE_BINANCE_KEY and PLUREX_CONFORMANCE_BINANCE_SECRET.

- If a component has a key of its own, add PLUREX_CONFORMANCE_BINANCE_SPOT_KEY, _USDM_KEY or _COINM_KEY, with its
  _SECRET. A component's own key is used in place of this one.

## Conformance

Run conformance off production wherever you can: DEMO before TEST, either of them before PROD, and PROD only as the last
resort or as an optional confirmation.

- This section is the plugin's plan. With no slice named, `./gradlew :provider-imp-binance:conformance` prints
  the status above, the two tables below and the lists of how to get each key, and runs nothing.
- A slice passes when no check failed and every skipped check is one the slice accepts, with its reason.
- The plan is declared in
  [`BinanceConformance.kt`](src/test/kotlin/io/plurex/sdk/provider/binance/live/BinanceConformance.kt).

Coverage, with a check on a market counted once for each kind of instrument:

| Surface | Slices that cover it | Checks | Passed | Failed | Not run | Not covered | Does not apply |
|---|---|---|---|---|---|---|---|
| venue, not tied to one market | `demo-futures-venue`, `prod-venue` | 34 | 30 | 0 | 0 | 0 | 4 |
| venue, spot | `prod-venue` | 28 | 13 | 0 | 0 | 0 | 15 |
| venue, usdm | `demo-futures-venue`, `prod-venue` | 56 | 47 | 0 | 0 | 0 | 9 |
| venue, coinm | `demo-futures-venue`, `prod-venue` | 56 | 51 | 0 | 0 | 0 | 5 |
| host, not tied to one market | `test-spot-host`, `test-spot-host-trade`, `demo-futures-host`, `demo-futures-host-trade`, `demo-spot-host` | 25 | 19 | 0 | 6 | 0 | 0 |
| host, spot | `test-spot-host`, `test-spot-host-trade`, `demo-spot-host` | 23 | 16 | 0 | 0 | 0 | 7 |
| host, usdm | `demo-futures-host`, `demo-futures-host-trade` | 23 | 0 | 0 | 23 | 0 | 0 |
| host, coinm | `demo-futures-host`, `demo-futures-host-trade` | 23 | 0 | 0 | 23 | 0 | 0 |

The slices, in the order to run them:

| Slice | Target | ENV | Components | Trading | Role | Last result |
|---|---|---|---|---|---|---|
| `test-spot-host` | host | TEST | spot | off | coverage | Passed: 32 passed, 0 failed, 16 skipped as accepted, 0 skipped unexpectedly, 2026-12-03 |
| `test-spot-host-trade` | host | TEST | spot | on | coverage | Passed: 35 passed, 0 failed, 13 skipped as accepted, 0 skipped unexpectedly, 2026-12-03 |
| `demo-futures-venue` | venue | DEMO | usdm, coinm | - | coverage | Passed: 137 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03 |
| `demo-futures-host` | host | DEMO | usdm, coinm | off | coverage | Not run |
| `demo-futures-host-trade` | host | DEMO | usdm, coinm | on | coverage | Not run |
| `demo-spot-host` | host | DEMO | spot | off | coverage | Not run |
| `prod-venue` | venue | PROD | spot, usdm, coinm | - | coverage: public market data needs no key, so production costs nothing, and it is the only place where every component's venue is read together | Passed: 156 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03 |
| `prod-host` | host | PROD | spot, usdm, coinm | off | optional confirmation: it repeats on real funds what the test network covers for spot and what Demo Trading covers for the futures | Not run |

### The steps

1. **`test-spot-host`**: the host on spot, with trading off.
   - Environment: TEST, spot.
   - Needs `PLUREX_CONFORMANCE_BINANCE_SPOT_KEY` and `_SECRET` in `conformance.test.env`.
     [Get the TEST key](#get-the-test-key)
   - Command: `./gradlew :provider-imp-binance:conformance -Pslice=test-spot-host`
   - Last result: Passed: 32 passed, 0 failed, 16 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - The suite picked the market `BTC-USDT-SPOT`.

2. **`test-spot-host-trade`**: the host on spot, with trading on, in `BTC-USDT-SPOT`.
   - Environment: TEST, spot.
   - Needs `PLUREX_CONFORMANCE_BINANCE_SPOT_KEY` and `_SECRET` in `conformance.test.env`.
     [Get the TEST key](#get-the-test-key)
   - Command: `./gradlew :provider-imp-binance:conformance -Pslice=test-spot-host-trade`
   - Last result: Passed: 35 passed, 0 failed, 13 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - Skipped, as accepted: what spot or this host does not declare (leverage, position mode, hedged positions,
     cancelling several orders by client order ID, transactions and their stream), and an order size below the minimum,
     which spot's size increment makes impossible.

3. **`demo-futures-venue`**: the venue on the perpetuals and dated futures of usdm and coinm.
   - Environment: DEMO, usdm and coinm.
   - Needs nothing: the venue takes no key.
   - Command: `./gradlew :provider-imp-binance:conformance -Pslice=demo-futures-venue`
   - Last result: Passed: 137 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - Skipped, as accepted: the two checks of a credential, which this venue does not take.

4. **`demo-futures-host`**: the host on usdm and coinm, with trading off, in `BTC-USDT-PERP` and `BTC-USD-PERPINV`.
   - Environment: DEMO, usdm and coinm.
   - Needs `PLUREX_CONFORMANCE_BINANCE_KEY` and `_SECRET` in `conformance.demo.env`.
     [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :provider-imp-binance:conformance -Pslice=demo-futures-host`
   - Last result: Not run

5. **`demo-futures-host-trade`**: the host on usdm and coinm, with trading on, in the same two markets.
   - Environment: DEMO, usdm and coinm.
   - Needs `PLUREX_CONFORMANCE_BINANCE_KEY` and `_SECRET` in `conformance.demo.env`.
     [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :provider-imp-binance:conformance -Pslice=demo-futures-host-trade`
   - Last result: Not run

6. **`demo-spot-host`**: the host on spot, under production's rules and filters, with trading off.
   - Environment: DEMO, spot.
   - Needs `PLUREX_CONFORMANCE_BINANCE_KEY` and `_SECRET` in `conformance.demo.env`.
     [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :provider-imp-binance:conformance -Pslice=demo-spot-host`
   - Last result: Not run
   - It repeats step 1 on DEMO, which is preferred to TEST where both can cover. Spot is covered either way.

7. **`prod-venue`**: the venue on all three components together. It runs on PROD because public market data needs no
   key, so running there costs nothing.
   - Environment: PROD, spot, usdm and coinm.
   - Needs nothing: the venue takes no key.
   - Command: `./gradlew :provider-imp-binance:conformance -Pslice=prod-venue`
   - Last result: Passed: 156 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - Markets: `BTC-USDT-SPOT`, `BTC-USDT-PERP`, `BTC-USD-PERPINV`, `BTC-USDT-FUT_20261225`, `BTC-USD-FUTINV_20261225`.

8. **`prod-host`**: **optional confirmation, last resort.** The host on all three components, on real funds. It covers
   nothing the steps above do not.
   - Environment: PROD, spot, usdm and coinm.
   - Needs `PLUREX_CONFORMANCE_BINANCE_KEY` and `_SECRET` in `conformance.prod.env`.
     [Get the PROD key](#get-the-prod-key)
   - Command: `./gradlew :provider-imp-binance:conformance -Pslice=prod-host`
   - Last result: Not run


- `./gradlew :provider-imp-binance:conformance -Penv=test` runs every slice of that environment whose key is set,
  and says which slices it left out and why. `demo` and `prod` work the same way.

### Where each part can be covered

- **The host on spot:** TEST or DEMO. The test network's key works on spot only.
- **The host on usdm and coinm:** off production, DEMO only. The test network has no futures.
- **The venue on spot:** PROD, by `prod-venue`. No slice reads spot's venue on TEST or DEMO.
- **The venue on usdm and coinm:** DEMO, and again on PROD.

### What is open

- The host on usdm and coinm, on Demo Trading: [issue 19](https://github.com/Plurex/plurex-sdk/issues/19).
- Trigger orders on futures, through the algo order service. They are built from Binance's documents and tested against
  Binance in memory. They have not run on Demo Trading. The `demo-futures-host` slices place a trigger limit order and
  cancel it. No check places a trigger market order or fires a trigger.
- What Binance's documents do not say of the algo order service, and a run would show:
  - whether the open algo orders still list an order whose trigger is reached
  - whether the algo service or the matching engine is first to report a fired order
  - whether the order that a trigger makes has the client order ID of the algo order
  - the error for reading or cancelling an algo order that is unknown or closed
  - what `actualQty` means when an algo order is read: Binance's example has it on an order that never triggered, so the
    host does not use it
  - whether an algo order that has the client order ID of another is refused, and with which error
  - whether margin is checked when an algo order is placed, or only when it triggers
- The maximum leverage of a futures market. Binance tells each market's own maximum to a signed request only, so the host
  declares 150, the highest of any market, until a call with a credential reads a futures market's leverage or its
  state, or sets its leverage. After that, every market of the same component declares its own. It has not run on Demo
  Trading.
- The host on PROD is not open: it is an optional confirmation, in step 8.

## Every host run

- It places orders on the account the key belongs to. Use an account kept for testing.
- It cancels every open order on the account before, during and after the run.
- It will not start on an account that holds a position. It closes no position, and it fails if the positions at the end
  differ from those at the start.
- No order trades unless the slice is a `-trade` slice. Otherwise every order rests at a price a fifth away from the top
  of the book, and is then cancelled.
- In a `-trade` slice, orders trade at the smallest size allowed, and what they buy or sell is traded back. The cost is
  the spread and the fees.
- Never give a key withdrawal permission.
- The slice with trading off is run before its `-trade` twin.

## Run settings

Each is optional. Set it in the shell, or in the environment's `conformance.<env>.env`.

| Variable | Default | Effect |
|---|---|---|
| `PLUREX_CONFORMANCE_EXCLUSIVE` | `true` | `false`: the account is shared, so the run cancels only its own orders. The checks that cancel every order are then skipped, and no slice accepts those skips |
| `PLUREX_CONFORMANCE_MARKETS` | the suite picks | the markets to check when the slice names none, such as `BTC-USDT-SPOT,BTC-USDT-PERP,BTC-USD-PERPINV` |
| `PLUREX_CONFORMANCE_SCOPES` | every scope the slice has | fewer scopes. The report of such a run is written as `<slice>-narrowed.txt`, and is not kept as the slice's result |
| `PLUREX_CONFORMANCE_ALLOW_POSITIONS` | `false` | `true` lets the run start on an account that holds a position |
| `PLUREX_CONFORMANCE_PATIENCE_SECONDS` | `5` | how long a check waits for the exchange to show the effect of a request |
| `PLUREX_CONFORMANCE_PAUSE_MILLIS` | `0` | the wait between checks |

- The slice decides whether orders trade. `PLUREX_CONFORMANCE_TRADE` is not read.
- A venue's slice reads `PLUREX_VENUE_CONFORMANCE_MARKETS`, `_SCOPES`, `_PATIENCE_SECONDS`, `_QUIET_SECONDS` and
  `_PAUSE_MILLIS`, for the same purposes.
- The full list:
  [`SliceRuns`](../provider-conformance/src/testFixtures/kotlin/io/plurex/sdk/conformance/live/SliceRun.kt).
- Reports are written to `build/reports/conformance/<slice>.txt` in this module, and are not committed.
- Results are written to `conformance/<slice>.tsv` in this module, and are committed: the plan reads each slice's last
  result from its file.

- A run gives the suite an order ID the host has never held, and a key that no account holds.
  `PLUREX_BINANCE_MISSING_ORDER_ID`, `PLUREX_BINANCE_BAD_KEY` and `PLUREX_BINANCE_BAD_SECRET` replace these. Each has a
  default.

## Keys

1. Run `./gradlew :provider-imp-binance:bootstrapConformance`.
   - It creates `conformance.test.env`, `conformance.demo.env` and `conformance.prod.env` at the root of the repository,
     or adds to the ones already there.
   - It writes only this plugin's variables, each set to `changeme`, under the list that says how to get its key.
   - It never changes a value that is already there.
2. For each slice you will run, replace `changeme` with the key and the secret.

- A variable left as `changeme`, or left empty, counts as not set. A slice that needs it fails before it makes any call.
- A variable already set in the shell is used in place of the one in the file. This is how a build server supplies a
  key.
- Git ignores `conformance.*.env`. A key is never committed, and never written in this document.

- Binance's demo and production files hold one key for all components. Where a component has a key of its own,
  `PLUREX_CONFORMANCE_BINANCE_SPOT_KEY`, `_USDM_KEY` or `_COINM_KEY`, with its `_SECRET`, is used in place of the shared
  key.
