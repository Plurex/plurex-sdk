# VALR: conformance

The provider plugin for VALR. Its provider, host and venue all have the ID `valr`.

## Conformance status

**Gaps**

- **not run: `prod-venue`:** 90 checks wait on this slice. It needs a production key, as PLUREX_CONFORMANCE_VALR_KEY and
  _SECRET in conformance.prod.env, on an account kept for testing; View access is enough
  - venue: DESCRIPTION 6, ORDER_BOOKS 4, TRADES 2, OBSERVATIONS 12, CANDLES 12, FUNDING 2, STREAMS 49, CREDENTIALS 3
- **not run: `prod-host`, `prod-host-trade`:** 71 checks wait on these slices. They need a production key, as
  PLUREX_CONFORMANCE_VALR_KEY and _SECRET in conformance.prod.env, on an account kept for testing
  - host: DESCRIPTION 3, PORTFOLIO 8, SETTINGS 8, ORDERS 42, STREAMS 4, TRANSACTIONS 2, CREDENTIALS 4

- The list above is the plan's own output. Every gap is a slice with no recorded run.
- The plugin was built and verified against production, with a production key. No report was kept. The venue last passed
  at release 0.3.0, with 60 checks passed and 1 skipped, before slices recorded their results.
- The counts in the list above and in the tables below are of the suite at release 0.10.0, which has more checks.
- A production key would close every gap, because VALR has no other environment. No key is kept in this
  repository: to run these slices, use a key of your own.

## Environments

| ENV | VALR's name for it | Conformance status |
|---|---|---|
| PROD | VALR | **Not run** on record |

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on a separate exchange with its own books, and maybe its own rules.
- VALR has no TEST and no DEMO environment. Its [API documentation](https://docs.valr.com/) mentions none.

Components: **UNIFORM**. Spot and the perpetuals share one API, one key and one account.

- The host trades the spot pairs and perpetuals that take orders.
- The venue reads every spot pair and perpetual VALR lists.
- `PLUREX_PROVIDER_VALR_ENV` must be `prod` or unset. `test` and `demo` are refused when the plugin is created.

## PROD: VALR

- **What it is:** real funds. Every slice runs here, because VALR has no other environment.
- **REST:** `api.valr.com`
- **Rate limit:** 30 calls a minute on VALR's public routes. A call that hits the limit is retried after a wait.

### Get the PROD key

1. Log in to valr.com on an account that holds nothing else, with two-factor authentication on: you cannot make a key
   without it. API Keys is in the account's drop-down menu.
2. For the venue's slice, tick View access only. For the host's slices, tick View access and Trade. Never tick Withdraw,
   and do not tick Transfer or Link Bank Account. Restricting the key to an IP address: not confirmed.
3. Funds, for the host's slices: a small amount. Spot: at least 5 of the quote asset (ZAR, USDT or USDC), in a market
   for BTC, ETH, SOL, BNB, XRP or DOGE. A perpetual: at least 5 of its settlement or quote asset, and enough collateral
   for the smallest order with a fifth to spare.
4. Run ./gradlew :provider-imp-valr:bootstrapConformance, then put the key and its secret in
   conformance.prod.env, as PLUREX_CONFORMANCE_VALR_KEY and PLUREX_CONFORMANCE_VALR_SECRET.

## Conformance

Run conformance off production wherever you can: DEMO before TEST, either of them before PROD, and PROD only as the last
resort or as an optional confirmation.

- This section is the plugin's plan. With no slice named, `./gradlew :provider-imp-valr:conformance` prints the
  status above, the two tables below and the lists of how to get each key, and runs nothing.
- A slice passes when no check failed and every skipped check is one the slice accepts, with its reason.
- The plan is declared in [`ValrConformance.kt`](src/test/kotlin/io/plurex/sdk/provider/valr/live/ValrConformance.kt).

Coverage, with a check on a market counted once for each kind of instrument:

| Surface | Slices that cover it | Checks | Passed | Failed | Not run | Not covered | Does not apply |
|---|---|---|---|---|---|---|---|
| venue, not tied to one market | `prod-venue` | 34 | 0 | 0 | 34 | 0 | 0 |
| venue, in each kind of market | `prod-venue` | 56 | 0 | 0 | 56 | 0 | 0 |
| host, not tied to one market | `prod-host`, `prod-host-trade` | 25 | 0 | 0 | 25 | 0 | 0 |
| host, in each kind of market | `prod-host`, `prod-host-trade` | 46 | 0 | 0 | 46 | 0 | 0 |

The slices, in the order to run them:

| Slice | Target | ENV | Components | Trading | Role | Last result |
|---|---|---|---|---|---|---|
| `prod-venue` | venue | PROD | - | - | coverage: VALR has no other environment | Not run |
| `prod-host` | host | PROD | - | off | coverage: VALR has no other environment | Not run |
| `prod-host-trade` | host | PROD | - | on | coverage: VALR has no other environment | Not run |

### The steps

1. **`prod-venue`**: the venue. It only reads, but unlike the other plugins' venues it needs a key: it uses the key for
   every read and signs every socket connection with it.
   - Environment: PROD.
   - Needs `PLUREX_CONFORMANCE_VALR_KEY` and `_SECRET` in `conformance.prod.env`. [Get the PROD key](#get-the-prod-key)
     View access is enough.
   - Command: `./gradlew :provider-imp-valr:conformance -Pslice=prod-venue`
   - Last result: Not run

2. **`prod-host`**: the host, with trading off.
   - Environment: PROD.
   - Needs `PLUREX_CONFORMANCE_VALR_KEY` and `_SECRET` in `conformance.prod.env`. [Get the PROD key](#get-the-prod-key)
     View access and Trade.
   - Command: `./gradlew :provider-imp-valr:conformance -Pslice=prod-host`
   - Last result: Not run

3. **`prod-host-trade`**: the host, with trading on.
   - Environment: PROD.
   - Needs `PLUREX_CONFORMANCE_VALR_KEY` and `_SECRET` in `conformance.prod.env`. [Get the PROD key](#get-the-prod-key)
     View access and Trade.
   - Command: `./gradlew :provider-imp-valr:conformance -Pslice=prod-host-trade`
   - Last result: Not run


- `./gradlew :provider-imp-valr:conformance -Penv=prod` runs every slice whose key is present, and says which
  slices it left out and why.
- `-Penv=test` and `-Penv=demo` are refused, because VALR has no slices in those environments.

### Where each part can be covered

- **The host and the venue:** PROD only. Each slice gives this as its reason for running on production.

### What is open

- Run every slice on production, with its result recorded: [issue 30](https://github.com/Plurex/plurex-sdk/issues/30).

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
| `PLUREX_CONFORMANCE_MARKETS` | the suite picks | the markets to check when the slice names none, such as `BTC-ZAR-SPOT,BTC-USDT-PERP` |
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
  `PLUREX_VALR_MISSING_ORDER_ID`, `PLUREX_VALR_BAD_KEY` and `PLUREX_VALR_BAD_SECRET` replace these. Each has a default.

## Keys

1. Run `./gradlew :provider-imp-valr:bootstrapConformance`.
   - It creates `conformance.prod.env` at the root of the repository, or adds to it if it is already there.
   - It writes only this plugin's variables, each set to `changeme`, under the list that says how to get its key.
   - It never changes a value that is already there.
2. For each slice you will run, replace `changeme` with the key and the secret.

- A variable left as `changeme`, or left empty, counts as not set. A slice that needs it fails before it makes any call.
- A variable already set in the shell is used in place of the one in the file. This is how a build server supplies a
  key.
- Git ignores `conformance.*.env`. A key is never committed, and never written in this document.
