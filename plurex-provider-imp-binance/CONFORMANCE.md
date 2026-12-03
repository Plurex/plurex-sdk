# Binance: conformance

The provider plugin for Binance: provider, host and venue `binance`.

## Conformance status

**Gaps**

- **host, algo:** not built: trigger orders on futures go through Binance's algo order service, which the host does not
  speak; it declares no trigger order in a futures market
- **not run: `demo-futures-host`, `demo-futures-host-trade`, `demo-spot-host`:** 52 checks wait on them. Needs a Demo
  Trading key, PLUREX_CONFORMANCE_BINANCE_KEY and _SECRET in conformance.demo.env, with funds in the wallets it trades
  from
  - host, usdm: PORTFOLIO 1, SETTINGS 4, ORDERS 18
  - host, coinm: PORTFOLIO 1, SETTINGS 4, ORDERS 18
  - host: PORTFOLIO 1, ORDERS 1, STREAMS 2, TRANSACTIONS 2

- The list above is the plan's own output. Each gap but the first closes with a Demo Trading key: none is held.
- The host on PROD is no gap. It is an optional confirmation: spot's host is covered on TEST and the futures' host
  is to be covered on DEMO, so nothing has to be run on real funds.
- The venue has no gap: every check that applies has passed, on DEMO for the futures and on PROD for all three.

## Environments

| ENV | Binance's name for it | CONFORMANCE_STATUS |
|---|---|---|
| TEST | Spot Test Network | **Verified** for spot's host, the one component it has: both slices passed, 2026-12-03 |
| DEMO | Demo Trading | **Partly verified**: the venue on usdm and coinm passed, 2026-12-03. No host slice run: no key |
| PROD | Binance | **Partly verified**: the venue on all components passed, 2026-12-03. The host is an optional confirmation, not run |

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on an exchange apart with books, and maybe rules, of its own.

Components: **split**. Each is a surface of its own, and a key may be good on one and not another.

| Component | What sets it apart | In `PLUREX_PROVIDER_BINANCE_COMPONENTS` |
|---|---|---|
| spot | its own hosts, account and wallet; the test network's key is of spot alone | `spot` |
| usdm | USDⓈ-M futures: its own hosts (`fapi`), account and wallet | `usdm` |
| coinm | COIN-M futures: its own hosts (`dapi`), account and wallet | `coinm` |
| algo | the futures APIs' algo order service: its own endpoints, order IDs and events, for trigger orders | not built |

- The host trades spot and the perpetuals of usdm and coinm.
- The venue reads those and the dated futures.
- `PLUREX_PROVIDER_BINANCE_ENV` picks the environment: `prod` (the default), `test` or `demo`.
- `PLUREX_PROVIDER_BINANCE_COMPONENTS` names the components, separated by commas. Unset, it is every component the
  environment has.
- A component the environment does not have is refused when the provider is made, naming what the environment has.
- A slice sets both. Nobody running a slice sets either.
- Each endpoint below can be set apart, which is for an environment Binance moves: `PLUREX_PROVIDER_BINANCE_`
  then `SPOT_REST_URL`, `SPOT_STREAM_URL`, `SPOT_WS_API_URL`, `USDM_REST_URL`, `USDM_STREAM_URL`, `COINM_REST_URL`
  or `COINM_STREAM_URL`.

## TEST: the Spot Test Network

- **What it is:** an exchange apart, for spot alone. Binance resets it about once a month.
- **Components:** spot.

| Component | REST | Streams |
|---|---|---|
| spot | `https://testnet.binance.vision` | `wss://stream.testnet.binance.vision`, signed socket `wss://ws-api.testnet.binance.vision/ws-api/v3` |

### Get the TEST key

1. Open https://testnet.binance.vision/ and log in with GitHub: the key is generated on that site once logged in. The
   path of the page it is generated on: not confirmed.
2. Generate an HMAC key, which is what the host signs with. Binance's pages call HMAC keys deprecated and recommend
   Ed25519, which the host does not sign with. The permissions offered there: not confirmed. Nothing can be withdrawn
   from the test network.
3. Funds: every account is given a balance in many assets when it registers. Nothing to ask for. Binance resets the
   network about once a month, and keys are kept through a reset.
4. Run ./gradlew :plurex-provider-imp-binance:bootstrapConformance, then put the key and its secret in
   conformance.test.env, as PLUREX_CONFORMANCE_BINANCE_SPOT_KEY and PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET.

- The key is good on spot alone: the test network has no futures.

## DEMO: Demo Trading

- **What it is:** pretend funds on production's features, limits and filters.
- **Components:** spot, usdm, coinm.
- `testnet.binancefuture.com`, Binance's older futures test network, redirects here.
- Binance's futures pages call these endpoints its testnet. By what its funds and prices are, it is DEMO.

| Component | REST | Streams |
|---|---|---|
| spot | `https://demo-api.binance.com` | `wss://demo-stream.binance.com`, signed socket `wss://demo-ws-api.binance.com/ws-api/v3` |
| usdm | `https://demo-fapi.binance.com` | `wss://demo-fstream.binance.com` |
| coinm | `https://demo-dapi.binance.com` | `wss://demo-dstream.binance.com` |

### Get the DEMO key

1. Log in to binance.com, click Binance Demo Trading, and open API Key Management:
   https://demo.binance.com/en/my/settings/api-management. Whether it asks anything beyond a Binance account: not
   confirmed.
2. The key types and the permissions offered there: not confirmed. The host needs an HMAC key that reads and trades.
   Never withdrawal.
3. Funds: the host's slices need USDT in the USDⓈ-M wallet and BTC in the COIN-M wallet. Spot's demo balance is reset
   from the UI. How the futures demo wallets are funded or topped up: not confirmed.
4. Run ./gradlew :plurex-provider-imp-binance:bootstrapConformance, then put the key and its secret in
   conformance.demo.env, as PLUREX_CONFORMANCE_BINANCE_KEY and PLUREX_CONFORMANCE_BINANCE_SECRET.

- Whether one key is good on spot, usdm and coinm together: not confirmed.
- Where a component's key is its own, add PLUREX_CONFORMANCE_BINANCE_SPOT_KEY, _USDM_KEY or _COINM_KEY, and its _SECRET:
  a component's own key is used before this one.

## PROD: Binance

- **What it is:** real funds. The last resort.
- **Components:** spot, usdm, coinm.

| Component | REST | Streams |
|---|---|---|
| spot | `https://api.binance.com` | `wss://stream.binance.com:9443`, signed socket `wss://ws-api.binance.com:443/ws-api/v3` |
| usdm | `https://fapi.binance.com` | `wss://fstream.binance.com` |
| coinm | `https://dapi.binance.com` | `wss://dstream.binance.com` |

### Get the PROD key

1. Log in to binance.com on an account kept for testing, and go to [Profile] - [Account] - [API Management], then
   [Create API]. Binance asks for two-factor authentication, a deposit to the Spot Wallet and a verified identity first.
2. Choose a system-generated key, which is HMAC. Tick [Enable Reading] and the trading permission of each component to
   be run; the labels of the trading boxes: not confirmed. Never the withdrawal permission. Restrict the key to your IP
   address: an HMAC key with unrestricted IP access can only read.
3. Funds: small. Spot: at least 5 USDT or USDC. A usdm perpetual: at least 5 of its settlement asset, and collateral for
   the least order with a fifth to spare. A coinm perpetual: a balance of its coin that does the same. Spot, usdm and
   coinm each have a wallet of their own.
4. Run ./gradlew :plurex-provider-imp-binance:bootstrapConformance, then put the key and its secret in
   conformance.prod.env, as PLUREX_CONFORMANCE_BINANCE_KEY and PLUREX_CONFORMANCE_BINANCE_SECRET.

- Where a component's key is its own, add PLUREX_CONFORMANCE_BINANCE_SPOT_KEY, _USDM_KEY or _COINM_KEY, and its _SECRET:
  a component's own key is used before this one.

## Conformance

Conformance is run off production wherever it can be: DEMO before TEST, either before PROD, and PROD only as the last
resort or as an optional confirmation.

- This section is the provider's plan: `./gradlew :plurex-provider-imp-binance:conformance`, with no slice named,
  prints the status above, the two tables below and the lists of how each key is had, and runs nothing.
- A slice passes when no check failed and no check was skipped but those the slice accepts, each with its reason.
- The plan is declared in
  [`BinanceConformance.kt`](src/test/kotlin/io/plurex/sdk/provider/binance/live/BinanceConformance.kt).

Coverage, counting a check of a market once for each kind of instrument:

| Surface | Slices that cover it | Checks | Passed | Failed | Not run | Not covered | Does not apply |
|---|---|---|---|---|---|---|---|
| venue, of no one market | `demo-futures-venue`, `prod-venue` | 34 | 30 | 0 | 0 | 0 | 4 |
| venue, spot | `prod-venue` | 28 | 13 | 0 | 0 | 0 | 15 |
| venue, usdm | `demo-futures-venue`, `prod-venue` | 56 | 47 | 0 | 0 | 0 | 9 |
| venue, coinm | `demo-futures-venue`, `prod-venue` | 56 | 51 | 0 | 0 | 0 | 5 |
| host, of no one market | `test-spot-host`, `test-spot-host-trade`, `demo-futures-host`, `demo-futures-host-trade`, `demo-spot-host` | 25 | 19 | 0 | 6 | 0 | 0 |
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
| `prod-venue` | venue | PROD | spot, usdm, coinm | - | coverage: public market data takes no key, so production costs nothing, and it is the one place every component's venue is read together | Passed: 156 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03 |
| `prod-host` | host | PROD | spot, usdm, coinm | off | optional confirmation: it repeats, on real funds, what the test network covers of spot and Demo Trading of the futures | Not run |

### The steps

1. **`test-spot-host`**: the host on spot, no order trading.
   - Environment: TEST, spot.
   - Needs: `conformance.test.env`: `PLUREX_CONFORMANCE_BINANCE_SPOT_KEY`, `_SECRET`. [Get the TEST
     key](#get-the-test-key)
   - Command: `./gradlew :plurex-provider-imp-binance:conformance -Pslice=test-spot-host`
   - Last result: Passed: 32 passed, 0 failed, 16 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - The suite picked `BTC-USDT-SPOT`.

2. **`test-spot-host-trade`**: the host on spot, orders trading, in `BTC-USDT-SPOT`.
   - Environment: TEST, spot.
   - Needs: `conformance.test.env`: `PLUREX_CONFORMANCE_BINANCE_SPOT_KEY`, `_SECRET`. [Get the TEST
     key](#get-the-test-key)
   - Command: `./gradlew :plurex-provider-imp-binance:conformance -Pslice=test-spot-host-trade`
   - Last result: Passed: 35 passed, 0 failed, 13 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - Skipped, as accepted: what spot or this host does not declare (leverage, position mode, hedged positions,
     cancelling several orders by client order ID, transactions and their stream), and a size under the least, which
     spot's increment leaves no room for.

3. **`demo-futures-venue`**: the venue on the perpetuals and dated futures of usdm and coinm.
   - Environment: DEMO, usdm and coinm.
   - Needs: nothing: the venue takes no key.
   - Command: `./gradlew :plurex-provider-imp-binance:conformance -Pslice=demo-futures-venue`
   - Last result: Passed: 137 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - Skipped, as accepted: the two checks of a credential, which this venue does not take.

4. **`demo-futures-host`**: the host on usdm and coinm, no order trading, in `BTC-USDT-PERP` and `BTC-USD-PERPINV`.
   - Environment: DEMO, usdm and coinm.
   - Needs: `conformance.demo.env`: `PLUREX_CONFORMANCE_BINANCE_KEY`, `_SECRET`. [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :plurex-provider-imp-binance:conformance -Pslice=demo-futures-host`
   - Last result: Not run

5. **`demo-futures-host-trade`**: the host on usdm and coinm, orders trading, in the same two markets.
   - Environment: DEMO, usdm and coinm.
   - Needs: `conformance.demo.env`: `PLUREX_CONFORMANCE_BINANCE_KEY`, `_SECRET`. [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :plurex-provider-imp-binance:conformance -Pslice=demo-futures-host-trade`
   - Last result: Not run

6. **`demo-spot-host`**: the host on spot, on production's rules and filters, no order trading.
   - Environment: DEMO, spot.
   - Needs: `conformance.demo.env`: `PLUREX_CONFORMANCE_BINANCE_KEY`, `_SECRET`. [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :plurex-provider-imp-binance:conformance -Pslice=demo-spot-host`
   - Last result: Not run
   - It repeats step 1 on DEMO, which is preferred to TEST where both can cover: spot is covered either way.

7. **`prod-venue`**: the venue on all three components together. On PROD because public market data takes no key, so it
   costs nothing.
   - Environment: PROD, spot, usdm and coinm.
   - Needs: nothing: the venue takes no key.
   - Command: `./gradlew :plurex-provider-imp-binance:conformance -Pslice=prod-venue`
   - Last result: Passed: 156 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - Markets: `BTC-USDT-SPOT`, `BTC-USDT-PERP`, `BTC-USD-PERPINV`, `BTC-USDT-FUT_20261225`, `BTC-USD-FUTINV_20261225`.

8. **`prod-host`**: **optional confirmation, last resort.** The host on all three components, on real funds. It covers
   nothing the steps above do not.
   - Environment: PROD, spot, usdm and coinm.
   - Needs: `conformance.prod.env`: `PLUREX_CONFORMANCE_BINANCE_KEY`, `_SECRET`. [Get the PROD key](#get-the-prod-key)
   - Command: `./gradlew :plurex-provider-imp-binance:conformance -Pslice=prod-host`
   - Last result: Not run


- `./gradlew :plurex-provider-imp-binance:conformance -Penv=test` runs every slice of an environment whose key is
  there, and says which it left out and why. The same for `demo` and `prod`.

### Where each part can be covered

- **The host on spot:** TEST or DEMO. The test network's key is of spot alone.
- **The host on usdm and coinm:** DEMO alone, off production. The test network has no futures.
- **The venue on spot:** PROD, by `prod-venue`. No slice reads spot's venue on TEST or DEMO.
- **The venue on usdm and coinm:** DEMO, and again on PROD.

### What is open

- **The host on usdm and coinm.** Never run against Binance, here or anywhere.
  - Needs: a Demo Trading key with funds in both futures wallets. Steps 4 and 5.
  - Covers: orders, fills, cancels, wallets, positions, margin states, leverage, position mode, income as
    transactions, the listen key and the futures order stream.
- **algo: trigger orders on futures.** Not built. The host declares no trigger order in a futures market.
  - Why: Binance takes `STOP`, `TAKE_PROFIT`, `STOP_MARKET`, `TAKE_PROFIT_MARKET` and `TRAILING_STOP_MARKET` on
    futures only through its algo order service, where an order has an ID and a life of its own.
  - Binance's pages:
    [New Algo
    Order](https://developers.binance.com/docs/derivatives/usds-margined-futures/trade/rest-api/New-Algo-Order)
    (`POST /fapi/v1/algoOrder`), and the [change log](https://developers.binance.com/docs/derivatives/change-log):
    2025-11-06 for USDⓈ-M, 2026-11-27 for COIN-M.
  - Not confirmed: the cancel and query paths, and COIN-M's paths.
  - To write:
    - the client's calls to submit, cancel and read an algo order;
    - the `ALGO_UPDATE` event read into the order stream;
    - an order ID that says which service holds the order;
    - the trigger order types in a futures market's declaration.
  - Check that then runs: `trigger-limit-order`, once for each futures market.
- **The host on PROD.** Not open: an optional confirmation. Step 8.
- **No exchange in memory.** The module's tests run the suite against no Binance held in memory, for the host or
  for the venue, so an ordinary build and CI run no conformance check on this plugin.
  - Its unit tests hold the client and the host to Binance's documented answers, call by call.
  - Bybit's and VALR's tests run the suite against an exchange in memory, for the host and the venue.

## Every host run

- It places orders on the account the key belongs to. Use an account kept for testing.
- It cancels every open order on the account: before, during and after.
- It does not start on an account that holds a position, closes none, and fails if the positions after are not
  those before.
- No order trades unless the slice is a `-trade` slice. Otherwise every order rests a fifth away from the top of
  book and is cancelled.
- In a `-trade` slice, orders trade at the least size and are traded back. The cost is the spread and the fees.
- A key never has withdrawal permission.
- The slice with trading off is run before its `-trade` twin.

## Run settings

Each is optional, and is set in the shell or in the environment's `conformance.<env>.env`.

| Variable | Default | Effect |
|---|---|---|
| `PLUREX_CONFORMANCE_EXCLUSIVE` | `true` | `false`: the account is shared, so only the run's own orders are cancelled. The checks that cancel every order are then skipped, which no slice accepts |
| `PLUREX_CONFORMANCE_MARKETS` | the suite picks | the markets to check, as `BTC-USDT-SPOT,BTC-USDT-PERP,BTC-USD-PERPINV`, where the slice names none |
| `PLUREX_CONFORMANCE_SCOPES` | every scope the slice has | fewer scopes. Such a run is written as `<slice>-narrowed.txt` and is not kept as the slice's result |
| `PLUREX_CONFORMANCE_ALLOW_POSITIONS` | `false` | `true` lets the run start on an account that holds a position |
| `PLUREX_CONFORMANCE_PATIENCE_SECONDS` | `5` | how long a check waits for the exchange to show what it was told |
| `PLUREX_CONFORMANCE_PAUSE_MILLIS` | `0` | the wait between checks |

- Whether orders trade is the slice's to say. `PLUREX_CONFORMANCE_TRADE` is not read.
- A venue's slice reads `PLUREX_VENUE_CONFORMANCE_MARKETS`, `_SCOPES`, `_PATIENCE_SECONDS`, `_QUIET_SECONDS` and
  `_PAUSE_MILLIS`, to the same ends.
- The full list:
  [`SliceRuns`](../plurex-provider-conformance/src/testFixtures/kotlin/io/plurex/sdk/conformance/live/SliceRun.kt).
- Reports: `build/reports/conformance/<slice>.txt` in this module. Not committed.
- Results: `conformance/<slice>.tsv` in this module. Committed: the plan reads each slice's last result from it.

- `PLUREX_BINANCE_MISSING_ORDER_ID`, `PLUREX_BINANCE_BAD_KEY` and `PLUREX_BINANCE_BAD_SECRET` replace the order
  ID the host has never held and the key no account holds, which a run gives the suite. Each has a default.

## Keys

1. Run `./gradlew :plurex-provider-imp-binance:bootstrapConformance`.
   - It makes `conformance.test.env`, `conformance.demo.env` and `conformance.prod.env` at the repository's root, or
     adds to the ones that are there.
   - It writes this provider's variables alone, each as `changeme`, under the list that says how its key is had.
   - It never changes a value that is there.
2. Replace `changeme` with the key and the secret, for the slices to be run.

- A variable left as `changeme`, or empty, is not set. A slice that needs it fails before any call is made.
- A variable the shell has already is used in place of the file's, which is how a build server gives a key.
- Git ignores `conformance.*.env`. A key is never committed, and never written in this document.

- Binance's demo and production files hold one key for every component. `PLUREX_CONFORMANCE_BINANCE_SPOT_KEY`,
  `_USDM_KEY` or `_COINM_KEY`, with its `_SECRET`, is used before it where a component's key is its own.
