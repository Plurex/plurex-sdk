# Bybit: conformance

The provider plugin for Bybit. Its provider, host and venue all have the ID `bybit`.

## Conformance status

**Fully covered**

- The line above is the plan's own output: every check that applies has passed, and no slice's last run failed.
- The host passed on PROD on 2026-12-30, on a real account, in `ETH-USDT-SPOT`, `ETH-USDT-PERP` and `BTC-USD-PERPINV`:
  first with trading off, and then with orders that traded at the smallest sizes.
- The venue passed on PROD on 2026-12-03.
- No key is kept in this repository: to run the host's slices, use a key of your own.

## Environments

| ENV | Bybit's name for it | Conformance status |
|---|---|---|
| DEMO | Demo Trading | **Not run**: no key |
| TEST | Testnet | **Not run**: no key |
| PROD | Bybit | **Verified**: the venue, 2026-12-03, and the host, 2026-12-30 |

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on a separate exchange with its own books, and maybe its own rules.

Components: **UNIFORM**. Spot and the perpetuals share one API (V5), one key and one account, in every environment.

- The host trades spot and the linear and inverse perpetuals.
- The venue reads those and the dated futures.
- `PLUREX_PROVIDER_BYBIT_ENV` picks the environment: `prod` (the default), `test` or `demo`.
- A slice sets it, so you do not set it when you run a slice.
- A key made in one environment is refused in the others.

## DEMO: Demo Trading

- **What it is:** pretend funds beside a real account, with production's rules and prices.
- **REST:** `api-demo.bybit.com`
- **Streams:** private ones alone, on `stream-demo.bybit.com`. Public data is production's, on `stream.bybit.com`.
- **The venue cannot be run here.** Demo has no public streams, and when the plugin is pointed at demo, it does not
  use production's either.
- **What the host calls that demo supports, according to
  [Bybit's list](https://bybit-exchange.github.io/docs/v5/demo):**
  - every read of market data;
  - order create, cancel, cancel all, open orders, order history and executions;
  - positions, set leverage and switch position mode;
  - wallet balance, account info, transaction log and collateral info;
  - the private streams.
- **Batch cancel** is listed only for linear contracts and options. The suite cancels several orders in the first market
  of a run, so the demo slices put `BTC-USDT-PERP` first.
- **Not on the list:** `/v5/user/query-api` and `/v5/ins-loan/loan-account`. The client can call both, but the host
  calls neither.
- So, as far as the source code and Bybit's page show, demo can cover everything the host declares. This has not been
  run.

### Get the DEMO key

1. Log in to https://www.bybit.com/, switch to Demo Trading, hover over your avatar and click API. Make the key there,
   not in the testnet's demo trading: https://bybit-exchange.github.io/docs/v5/demo.
2. Choose System-generated API Keys, which are HMAC keys. Permissions: read and write; orders and positions, for spot
   and for derivatives; and the wallet, read only. Never give withdrawal, and do not give transfer. Not confirmed: the
   exact labels of the boxes, and what the page says about binding an IP address.
3. Funds: POST /v5/account/demo-apply-money on api-demo.bybit.com adds BTC, ETH, USDT or USDC to the demo account, at
   most once a minute. Whether the demo account's pages have a button for it: not confirmed.
4. Run ./gradlew :provider-imp-bybit:bootstrapConformance, then put the key and its secret in
   conformance.demo.env, as PLUREX_CONFORMANCE_BYBIT_KEY and PLUREX_CONFORMANCE_BYBIT_SECRET.

## TEST: the testnet

- **What it is:** a separate exchange, with its own prices and books.
- **REST:** `api-testnet.bybit.com`
- **Streams:** `stream-testnet.bybit.com`, public and private.

### Get the TEST key

1. Open https://testnet.bybit.com/app/user/api-management while logged in to an account registered on testnet.bybit.com.
   Not confirmed on Bybit's pages: that this account is separate from your bybit.com account.
2. Choose System-generated API Keys, which are HMAC keys. Permissions: read and write; orders and positions, for spot
   and for derivatives; and the wallet, read only. Never give withdrawal, and do not give transfer. Not confirmed: the
   exact labels of the boxes, and what the page says about binding an IP address.
3. Funds: test coins in the unified trading account. You can request them on the testnet's Assets page once every 24
   hours: https://www.bybit.com/en/help-center/article/How-to-Request-Test-Coins-on-Testnet. That page could not be
   reached to confirm this.
4. Run ./gradlew :provider-imp-bybit:bootstrapConformance, then put the key and its secret in
   conformance.test.env, as PLUREX_CONFORMANCE_BYBIT_KEY and PLUREX_CONFORMANCE_BYBIT_SECRET.

## PROD: Bybit

- **What it is:** real funds. The last resort: Bybit does not offer demo trading and the testnet in every country, and
  where neither opens, only production covers the host.
- **REST:** `api.bybit.com`
- **Streams:** `stream.bybit.com`
- **Closed orders:** Bybit's order history leaves out an order that closed with nothing traded, unless it is asked for
  by its status. It then lists it for 24 hours, and refuses a start time more than 7 days ago
  ([Get Order History](https://bybit-exchange.github.io/docs/v5/order/order-list)). The plugin asks for both and merges
  them. An order is found by its ID or its client order ID as before.

### Get the PROD key

1. Open https://www.bybit.com/app/user/api-management while logged in to an account you keep for testing.
2. Choose System-generated API Keys, which are HMAC keys. Permissions: read and write; orders and positions, for spot
   and for derivatives; and the wallet, read only. Never give withdrawal, and do not give transfer. Not confirmed: the
   exact labels of the boxes, and what the page says about binding an IP address.
3. Funds: a small amount, in the unified trading account. Spot: at least 6 USDT or USDC. A linear perpetual: at least 5
   of its settlement asset, and enough collateral for the smallest order with a fifth to spare. An inverse perpetual:
   enough of its coin to do the same.
4. Run ./gradlew :provider-imp-bybit:bootstrapConformance, then put the key and its secret in
   conformance.prod.env, as PLUREX_CONFORMANCE_BYBIT_KEY and PLUREX_CONFORMANCE_BYBIT_SECRET.

## Conformance

Run conformance off production wherever you can: DEMO before TEST, either of them before PROD, and PROD only as the last
resort.

- This section is the plugin's plan. With no slice named, `./gradlew :provider-imp-bybit:conformance` prints
  the status above, the two tables below and the lists of how to get each key, and runs nothing.
- A slice passes when no check failed and every skipped check is one the slice accepts, with its reason.
- The plan is declared in
  [`BybitConformance.kt`](src/test/kotlin/io/plurex/sdk/provider/bybit/live/BybitConformance.kt).

Coverage, with a check on a market counted once for each kind of instrument:

| Surface | Slices that cover it | Checks | Passed | Failed | Not run | Not covered | Does not apply |
|---|---|---|---|---|---|---|---|
| venue, not tied to one market | `test-venue`, `prod-venue` | 34 | 28 | 0 | 0 | 0 | 6 |
| venue, in each kind of market | `test-venue`, `prod-venue` | 140 | 107 | 0 | 0 | 0 | 33 |
| host, not tied to one market | `demo-host`, `demo-host-trade`, `test-host`, `test-host-trade`, `prod-host`, `prod-host-trade` | 25 | 23 | 0 | 0 | 0 | 2 |
| host, in each kind of market | `demo-host`, `demo-host-trade`, `test-host`, `test-host-trade`, `prod-host`, `prod-host-trade` | 69 | 56 | 0 | 0 | 0 | 13 |

The slices, in the order to run them:

| Slice | Target | ENV | Components | Trading | Role | Last result |
|---|---|---|---|---|---|---|
| `demo-host` | host | DEMO | - | off | coverage | Not run |
| `demo-host-trade` | host | DEMO | - | on | coverage | Not run |
| `test-host` | host | TEST | - | off | coverage | Not run |
| `test-host-trade` | host | TEST | - | on | coverage | Not run |
| `test-venue` | venue | TEST | - | - | coverage | Not run |
| `prod-venue` | venue | PROD | - | - | coverage: public market data needs no key, so production costs nothing; demo trading has no public streams, and the testnet's books are its own | Passed: 151 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03 |
| `prod-host` | host | PROD | - | off | coverage: Bybit does not offer demo trading and the testnet in every country, so where neither opens, only production covers the host | Passed: 69 passed, 0 failed, 25 skipped as accepted, 0 skipped unexpectedly, 2026-12-30 |
| `prod-host-trade` | host | PROD | - | on | coverage: Bybit does not offer demo trading and the testnet in every country, so where neither opens, only production covers the host | Passed: 79 passed, 0 failed, 15 skipped as accepted, 0 skipped unexpectedly, 2026-12-30 |

### The steps

1. **`demo-host`**: the host, with trading off, in `BTC-USDT-PERP`, `BTC-USDT-SPOT` and `BTC-USD-PERPINV`.
   - Environment: DEMO.
   - Needs `PLUREX_CONFORMANCE_BYBIT_KEY` and `_SECRET` in `conformance.demo.env`. [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :provider-imp-bybit:conformance -Pslice=demo-host`
   - Last result: Not run

2. **`demo-host-trade`**: the host, with trading on, in the same three markets.
   - Environment: DEMO.
   - Needs `PLUREX_CONFORMANCE_BYBIT_KEY` and `_SECRET` in `conformance.demo.env`. [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :provider-imp-bybit:conformance -Pslice=demo-host-trade`
   - Last result: Not run

3. **`test-host`**: the host, with trading off, on the testnet's own books. Together with step 4, it tests what steps 1
   and 2 test. Use it when you have a testnet key but no demo key.
   - Environment: TEST.
   - Needs `PLUREX_CONFORMANCE_BYBIT_KEY` and `_SECRET` in `conformance.test.env`. [Get the TEST key](#get-the-test-key)
   - Command: `./gradlew :provider-imp-bybit:conformance -Pslice=test-host`
   - Last result: Not run

4. **`test-host-trade`**: the host on the testnet, with trading on.
   - Environment: TEST.
   - Needs `PLUREX_CONFORMANCE_BYBIT_KEY` and `_SECRET` in `conformance.test.env`. [Get the TEST key](#get-the-test-key)
   - Command: `./gradlew :provider-imp-bybit:conformance -Pslice=test-host-trade`
   - Last result: Not run

5. **`test-venue`**: the venue on the testnet's own markets and books.
   - Environment: TEST.
   - Needs nothing: the venue takes no key.
   - Command: `./gradlew :provider-imp-bybit:conformance -Pslice=test-venue`
   - Last result: Not run

6. **`prod-venue`**: the venue, on PROD. Public market data needs no key, so running it there costs nothing. Demo has no
   public streams, and the testnet has its own books.
   - Environment: PROD.
   - Needs nothing: the venue takes no key.
   - Command: `./gradlew :provider-imp-bybit:conformance -Pslice=prod-venue`
   - Last result: Passed: 151 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - Markets: `BTC-USDT-SPOT`, `BTC-USDT-PERP`, `BTC-USD-PERPINV`, `BTC-USDT-FUT_20261204`, `BTC-USD-FUTINV_20261225`.
     Skipped, as accepted: the two checks of a credential, which this venue does not take.

7. **`prod-host`**: the host on real funds, with trading off. Use it where Bybit offers you neither demo trading nor the
   testnet.
   - Environment: PROD.
   - Needs `PLUREX_CONFORMANCE_BYBIT_KEY` and `_SECRET` in `conformance.prod.env`. [Get the PROD key](#get-the-prod-key)
   - Command: `./gradlew :provider-imp-bybit:conformance -Pslice=prod-host`
   - Last result: Passed: 69 passed, 0 failed, 25 skipped as accepted, 0 skipped unexpectedly, 2026-12-30
   - Markets: `ETH-USDT-SPOT`, `ETH-USDT-PERP`, `BTC-USD-PERPINV`, named in `PLUREX_CONFORMANCE_MARKETS`.

8. **`prod-host-trade`**: the host on real funds, with trading on. The orders trade at the smallest sizes, and cost the
   spread and the fees.
   - Environment: PROD.
   - Needs `PLUREX_CONFORMANCE_BYBIT_KEY` and `_SECRET` in `conformance.prod.env`. [Get the PROD key](#get-the-prod-key)
   - Command: `./gradlew :provider-imp-bybit:conformance -Pslice=prod-host-trade`
   - Last result: Passed: 79 passed, 0 failed, 15 skipped as accepted, 0 skipped unexpectedly, 2026-12-30
   - Markets: `ETH-USDT-SPOT`, `ETH-USDT-PERP`, `BTC-USD-PERPINV`, named in `PLUREX_CONFORMANCE_MARKETS`.

- `./gradlew :provider-imp-bybit:conformance -Penv=demo` runs every DEMO slice whose key is present, and says
  which slices it left out and why. It works the same for `test` and `prod`.

### Where each part can be covered

- **The host:** DEMO, which has production's rules, TEST, or PROD. Any of them covers it; DEMO is preferred.
- **The venue:** PROD, or TEST with its own books. Not DEMO, which has no public streams.

### What is open

- A trade whose price did not fit the market's price increment, seen once by `prod-venue`:
  [issue 26](https://github.com/Plurex/plurex-sdk/issues/26).
- Not running the venue on TEST is not a gap: the venue is covered on PROD. See step 5.
- Not running the host on DEMO or TEST is not a gap: the host is covered on PROD, in steps 7 and 8.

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
  `PLUREX_BYBIT_MISSING_ORDER_ID`, `PLUREX_BYBIT_BAD_KEY` and `PLUREX_BYBIT_BAD_SECRET` replace these. Each has a
  default.

## Keys

1. Run `./gradlew :provider-imp-bybit:bootstrapConformance`.
   - It creates `conformance.demo.env`, `conformance.test.env` and `conformance.prod.env` at the root of the repository,
     or adds to the ones already there.
   - It writes only this plugin's variables, each set to `changeme`, under the list that says how to get its key.
   - It never changes a value that is already there.
2. For each slice you will run, replace `changeme` with the key and the secret.

- A variable left as `changeme`, or left empty, counts as not set. A slice that needs it fails before it makes any call.
- A variable already set in the shell is used in place of the one in the file. This is how a build server supplies a
  key.
- Git ignores `conformance.*.env`. A key is never committed, and never written in this document.
