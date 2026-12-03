# Bybit: conformance

The provider plugin for Bybit: provider, host and venue `bybit`.

## Conformance status

**Gaps**

- **not run: `demo-host`, `demo-host-trade`, `test-host`, `test-host-trade`:** 94 checks wait on them. Needs a Demo
  Trading key, PLUREX_CONFORMANCE_BYBIT_KEY and _SECRET in conformance.demo.env, with demo funds; or a testnet key,
  PLUREX_CONFORMANCE_BYBIT_KEY and _SECRET in conformance.test.env, with test coins in the unified account
  - host: DESCRIPTION 3, PORTFOLIO 9, SETTINGS 12, ORDERS 60, STREAMS 4, TRANSACTIONS 2, CREDENTIALS 4

- The list above is the plan's own output. Every gap is the host's, and closes with a demo trading key or a
  testnet key: neither is held. No production key is needed.
- The plugin was built and verified against production, with a production key. No report of the host was kept,
  so the host is not run on record.
- The host on PROD is no gap. It is an optional confirmation of what DEMO or TEST covers.
- The venue has no gap: every check that applies passed on PROD, 2026-12-03.

## Environments

| ENV | Bybit's name for it | CONFORMANCE_STATUS |
|---|---|---|
| DEMO | Demo Trading | **Not run**: no key |
| TEST | Testnet | **Not run**: no key |
| PROD | Bybit | **Partly verified**: the venue passed, 2026-12-03. The host is an optional confirmation, not run on record |

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on an exchange apart with books, and maybe rules, of its own.

Components: **UNIFORM**. Spot and the perpetuals are one API (V5), one key and one account, in every environment.

- The host trades spot and the linear and inverse perpetuals.
- The venue reads those and the dated futures.
- `PLUREX_PROVIDER_BYBIT_ENV` picks the environment: `prod` (the default), `test` or `demo`.
- A slice sets it. Nobody running a slice does.
- A key of one environment is refused by the others.

## DEMO: Demo Trading

- **What it is:** pretend funds beside a real account, with production's rules and prices.
- **REST:** `api-demo.bybit.com`
- **Streams:** private ones alone, on `stream-demo.bybit.com`. Public data is production's, on `stream.bybit.com`.
- **The venue cannot be run here.** Demo serves no public stream, and the provider pointed at demo follows none
  of production's.
- **What the host calls, by [Bybit's list](https://bybit-exchange.github.io/docs/v5/demo) of what demo serves:**
  - every market read;
  - order create, cancel, cancel all, open orders, order history and executions;
  - positions, set leverage and switch position mode;
  - wallet balance, account info, transaction log and collateral info;
  - the private streams.
- **Batch cancel** is listed for linear contracts and options alone. The suite cancels several orders in the
  first market of a run, so the demo slices put `BTC-USDT-PERP` first.
- **Not on the list:** `/v5/user/query-api` and `/v5/ins-loan/loan-account`. The client can call both, and the
  host calls neither.
- So demo can cover everything the host declares, as far as the source and Bybit's page say. Not run.

### Get the DEMO key

1. Log in to https://www.bybit.com/, switch to Demo Trading, hover over the user's avatar and click API. Not from the
   testnet's demo trading: https://bybit-exchange.github.io/docs/v5/demo.
2. Choose System-generated API Keys, which are HMAC. Permissions: read and write; orders and positions, for spot and for
   derivatives; the wallet, to read. Never withdrawal, and no transfer. The labels of the boxes, and what the page says
   of binding an IP address: not confirmed.
3. Funds: POST /v5/account/demo-apply-money on api-demo.bybit.com adds BTC, ETH, USDT or USDC to the demo account, once
   a minute. A button for it in the demo account's pages: not confirmed.
4. Run ./gradlew :plurex-provider-imp-bybit:bootstrapConformance, then put the key and its secret in
   conformance.demo.env, as PLUREX_CONFORMANCE_BYBIT_KEY and PLUREX_CONFORMANCE_BYBIT_SECRET.

## TEST: the testnet

- **What it is:** an exchange apart, with prices and books of its own.
- **REST:** `api-testnet.bybit.com`
- **Streams:** `stream-testnet.bybit.com`, public and private.

### Get the TEST key

1. Open https://testnet.bybit.com/app/user/api-management, logged in to an account registered on testnet.bybit.com. That
   it is an account apart from bybit.com's: not confirmed on Bybit's pages.
2. Choose System-generated API Keys, which are HMAC. Permissions: read and write; orders and positions, for spot and for
   derivatives; the wallet, to read. Never withdrawal, and no transfer. The labels of the boxes, and what the page says
   of binding an IP address: not confirmed.
3. Funds: test coins, asked for on the testnet's Assets page once in 24 hours, in the unified trading account:
   https://www.bybit.com/en/help-center/article/How-to-Request-Test-Coins-on-Testnet. That page could not be reached to
   confirm it.
4. Run ./gradlew :plurex-provider-imp-bybit:bootstrapConformance, then put the key and its secret in
   conformance.test.env, as PLUREX_CONFORMANCE_BYBIT_KEY and PLUREX_CONFORMANCE_BYBIT_SECRET.

## PROD: Bybit

- **What it is:** real funds. The last resort.
- **REST:** `api.bybit.com`
- **Streams:** `stream.bybit.com`

### Get the PROD key

1. Open https://www.bybit.com/app/user/api-management, logged in to an account kept for testing.
2. Choose System-generated API Keys, which are HMAC. Permissions: read and write; orders and positions, for spot and for
   derivatives; the wallet, to read. Never withdrawal, and no transfer. The labels of the boxes, and what the page says
   of binding an IP address: not confirmed.
3. Funds: small, in the unified trading account. Spot: at least 5 USDT or USDC. A linear perpetual: at least 5 of its
   settlement asset, and collateral for the least order with a fifth to spare. An inverse perpetual: a balance of its
   coin that does the same.
4. Run ./gradlew :plurex-provider-imp-bybit:bootstrapConformance, then put the key and its secret in
   conformance.prod.env, as PLUREX_CONFORMANCE_BYBIT_KEY and PLUREX_CONFORMANCE_BYBIT_SECRET.

## Conformance

Conformance is run off production wherever it can be: DEMO before TEST, either before PROD, and PROD only as the last
resort or as an optional confirmation.

- This section is the provider's plan: `./gradlew :plurex-provider-imp-bybit:conformance`, with no slice named,
  prints the status above, the two tables below and the lists of how each key is had, and runs nothing.
- A slice passes when no check failed and no check was skipped but those the slice accepts, each with its reason.
- The plan is declared in
  [`BybitConformance.kt`](src/test/kotlin/io/plurex/sdk/provider/bybit/live/BybitConformance.kt).

Coverage, counting a check of a market once for each kind of instrument:

| Surface | Slices that cover it | Checks | Passed | Failed | Not run | Not covered | Does not apply |
|---|---|---|---|---|---|---|---|
| venue, of no one market | `test-venue`, `prod-venue` | 34 | 28 | 0 | 0 | 0 | 6 |
| venue, in each kind of market | `test-venue`, `prod-venue` | 140 | 107 | 0 | 0 | 0 | 33 |
| host, of no one market | `demo-host`, `demo-host-trade`, `test-host`, `test-host-trade` | 25 | 0 | 0 | 25 | 0 | 0 |
| host, in each kind of market | `demo-host`, `demo-host-trade`, `test-host`, `test-host-trade` | 69 | 0 | 0 | 69 | 0 | 0 |

The slices, in the order to run them:

| Slice | Target | ENV | Components | Trading | Role | Last result |
|---|---|---|---|---|---|---|
| `demo-host` | host | DEMO | - | off | coverage | Not run |
| `demo-host-trade` | host | DEMO | - | on | coverage | Not run |
| `test-host` | host | TEST | - | off | coverage | Not run |
| `test-host-trade` | host | TEST | - | on | coverage | Not run |
| `test-venue` | venue | TEST | - | - | coverage | Not run |
| `prod-venue` | venue | PROD | - | - | coverage: public market data takes no key, so production costs nothing; demo trading serves no public stream, and the testnet's books are its own | Passed: 151 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03 |
| `prod-host` | host | PROD | - | off | optional confirmation: it repeats, on real funds, what demo trading or the testnet covers | Not run |

### The steps

1. **`demo-host`**: the host, no order trading, in `BTC-USDT-PERP`, `BTC-USDT-SPOT` and `BTC-USD-PERPINV`.
   - Environment: DEMO.
   - Needs: `conformance.demo.env`: `PLUREX_CONFORMANCE_BYBIT_KEY`, `_SECRET`. [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :plurex-provider-imp-bybit:conformance -Pslice=demo-host`
   - Last result: Not run

2. **`demo-host-trade`**: the host, orders trading, in the same three markets.
   - Environment: DEMO.
   - Needs: `conformance.demo.env`: `PLUREX_CONFORMANCE_BYBIT_KEY`, `_SECRET`. [Get the DEMO key](#get-the-demo-key)
   - Command: `./gradlew :plurex-provider-imp-bybit:conformance -Pslice=demo-host-trade`
   - Last result: Not run

3. **`test-host`**: the host, no order trading, on the testnet's own books. It covers what steps 1 and 2 do, where a
   testnet key is the one that is held.
   - Environment: TEST.
   - Needs: `conformance.test.env`: `PLUREX_CONFORMANCE_BYBIT_KEY`, `_SECRET`. [Get the TEST key](#get-the-test-key)
   - Command: `./gradlew :plurex-provider-imp-bybit:conformance -Pslice=test-host`
   - Last result: Not run

4. **`test-host-trade`**: the host, orders trading, on the testnet.
   - Environment: TEST.
   - Needs: `conformance.test.env`: `PLUREX_CONFORMANCE_BYBIT_KEY`, `_SECRET`. [Get the TEST key](#get-the-test-key)
   - Command: `./gradlew :plurex-provider-imp-bybit:conformance -Pslice=test-host-trade`
   - Last result: Not run

5. **`test-venue`**: the venue on the testnet's own markets and books.
   - Environment: TEST.
   - Needs: nothing: the venue takes no key.
   - Command: `./gradlew :plurex-provider-imp-bybit:conformance -Pslice=test-venue`
   - Last result: Not run

6. **`prod-venue`**: the venue. On PROD because public market data takes no key, so it costs nothing; demo serves no
   public stream, and the testnet's books are its own.
   - Environment: PROD.
   - Needs: nothing: the venue takes no key.
   - Command: `./gradlew :plurex-provider-imp-bybit:conformance -Pslice=prod-venue`
   - Last result: Passed: 151 passed, 0 failed, 2 skipped as accepted, 0 skipped unexpectedly, 2026-12-03
   - Markets: `BTC-USDT-SPOT`, `BTC-USDT-PERP`, `BTC-USD-PERPINV`, `BTC-USDT-FUT_20261204`, `BTC-USD-FUTINV_20261225`.
     Skipped, as accepted: the two checks of a credential, which this venue does not take.

7. **`prod-host`**: **optional confirmation, last resort.** The host on real funds. It covers nothing the steps above do
   not.
   - Environment: PROD.
   - Needs: `conformance.prod.env`: `PLUREX_CONFORMANCE_BYBIT_KEY`, `_SECRET`. [Get the PROD key](#get-the-prod-key)
   - Command: `./gradlew :plurex-provider-imp-bybit:conformance -Pslice=prod-host`
   - Last result: Not run


- `./gradlew :plurex-provider-imp-bybit:conformance -Penv=demo` runs every slice of an environment whose key is
  there, and says which it left out and why. The same for `test` and `prod`.

### Where each part can be covered

- **The host:** DEMO, which has production's rules, or TEST. Either covers it; DEMO is preferred.
- **The venue:** PROD, or TEST on books of its own. Not DEMO, which serves no public stream.

### What is open

- **The host, on record.** Built and verified against production with a production key. No report was kept.
  - Needs: a demo trading key, or a testnet key. Steps 1 and 2, or 3 and 4.
- **The venue on TEST.** Step 5. Not run. No gap: the venue is covered on PROD.
- **The host on PROD.** Not open: an optional confirmation. Step 7.
- **A trade off its price increment.** One run of `prod-venue` on 2026-12-03 failed `stream-of-several-trade`:
  the trade stream gave a trade of `BTC-USDT-SPOT` whose price is no multiple of the increment 0.1. The run
  before it and the run after it passed all 151. Not explained.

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

- `PLUREX_BYBIT_MISSING_ORDER_ID`, `PLUREX_BYBIT_BAD_KEY` and `PLUREX_BYBIT_BAD_SECRET` replace the order ID
  the host has never held and the key no account holds, which a run gives the suite. Each has a default.

## Keys

1. Run `./gradlew :plurex-provider-imp-bybit:bootstrapConformance`.
   - It makes `conformance.demo.env`, `conformance.test.env` and `conformance.prod.env` at the repository's root, or
     adds to the ones that are there.
   - It writes this provider's variables alone, each as `changeme`, under the list that says how its key is had.
   - It never changes a value that is there.
2. Replace `changeme` with the key and the secret, for the slices to be run.

- A variable left as `changeme`, or empty, is not set. A slice that needs it fails before any call is made.
- A variable the shell has already is used in place of the file's, which is how a build server gives a key.
- Git ignores `conformance.*.env`. A key is never committed, and never written in this document.
