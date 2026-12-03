# VALR: conformance

The provider plugin for VALR: provider, host and venue `valr`.

## Conformance status

**Gaps**

- **not run: `prod-venue`:** 90 checks wait on it. Needs a production key, PLUREX_CONFORMANCE_VALR_KEY and _SECRET in
  conformance.prod.env, on an account kept for testing; View access is enough
  - venue: DESCRIPTION 6, ORDER_BOOKS 4, TRADES 2, OBSERVATIONS 12, CANDLES 12, FUNDING 2, STREAMS 49, CREDENTIALS 3
- **not run: `prod-host`, `prod-host-trade`:** 71 checks wait on them. Needs a production key,
  PLUREX_CONFORMANCE_VALR_KEY and _SECRET in conformance.prod.env, on an account kept for testing
  - host: DESCRIPTION 3, PORTFOLIO 8, SETTINGS 8, ORDERS 42, STREAMS 4, TRANSACTIONS 2, CREDENTIALS 4

- The list above is the plan's own output. Every gap is a slice not run on record.
- The plugin was built and verified against production, with a production key. No report was kept: the venue
  last passed 60 checks with 1 skipped at release 0.3.0, before a slice kept its result.
- Every gap closes with a production key, because VALR has no other environment. None is held here.

## Environments

| ENV | VALR's name for it | CONFORMANCE_STATUS |
|---|---|---|
| PROD | VALR | **Not run** on record |

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on an exchange apart with books, and maybe rules, of its own.
- VALR has no TEST and no DEMO. Its [API documentation](https://docs.valr.com/) names none.

Components: **UNIFORM**. Spot and the perpetuals are one API, one key and one account.

- The host trades the spot pairs and perpetuals that take orders.
- The venue reads every spot pair and perpetual VALR lists.
- `PLUREX_PROVIDER_VALR_ENV` is `prod` or unset. `test` and `demo` are refused when the provider is made.

## PROD: VALR

- **What it is:** real funds. Every slice is here, because there is nowhere else.
- **REST:** `api.valr.com`
- **Rate limit:** 30 calls a minute on VALR's public routes. A limited call is tried again after a wait.

### Get the PROD key

1. Log in to valr.com on an account that holds nothing else, with two-factor authentication on: a key cannot be made
   without it. API Keys is in the account's drop-down menu.
2. Tick View access alone for the venue's slice; View access and Trade for the host's. Never Withdraw, and not Transfer
   or Link Bank Account. A restriction to an IP address: not confirmed.
3. Funds, for the host's slices: small. Spot: at least 5 of the quote asset (ZAR, USDT or USDC), in a market of BTC,
   ETH, SOL, BNB, XRP or DOGE. A perpetual: at least 5 of its settlement or quote asset, and collateral for the least
   order with a fifth to spare.
4. Run ./gradlew :plurex-provider-imp-valr:bootstrapConformance, then put the key and its secret in
   conformance.prod.env, as PLUREX_CONFORMANCE_VALR_KEY and PLUREX_CONFORMANCE_VALR_SECRET.

## Conformance

Conformance is run off production wherever it can be: DEMO before TEST, either before PROD, and PROD only as the last
resort or as an optional confirmation.

- This section is the provider's plan: `./gradlew :plurex-provider-imp-valr:conformance`, with no slice named,
  prints the status above, the two tables below and the lists of how each key is had, and runs nothing.
- A slice passes when no check failed and no check was skipped but those the slice accepts, each with its reason.
- The plan is declared in [`ValrConformance.kt`](src/test/kotlin/io/plurex/sdk/provider/valr/live/ValrConformance.kt).

Coverage, counting a check of a market once for each kind of instrument:

| Surface | Slices that cover it | Checks | Passed | Failed | Not run | Not covered | Does not apply |
|---|---|---|---|---|---|---|---|
| venue, of no one market | `prod-venue` | 34 | 0 | 0 | 34 | 0 | 0 |
| venue, in each kind of market | `prod-venue` | 56 | 0 | 0 | 56 | 0 | 0 |
| host, of no one market | `prod-host`, `prod-host-trade` | 25 | 0 | 0 | 25 | 0 | 0 |
| host, in each kind of market | `prod-host`, `prod-host-trade` | 46 | 0 | 0 | 46 | 0 | 0 |

The slices, in the order to run them:

| Slice | Target | ENV | Components | Trading | Role | Last result |
|---|---|---|---|---|---|---|
| `prod-venue` | venue | PROD | - | - | coverage: VALR has no other environment | Not run |
| `prod-host` | host | PROD | - | off | coverage: VALR has no other environment | Not run |
| `prod-host-trade` | host | PROD | - | on | coverage: VALR has no other environment | Not run |

### The steps

1. **`prod-venue`**: the venue. It only reads. Unlike the other plugins' it takes a key: it makes every read with it and
   signs every socket.
   - Environment: PROD.
   - Needs: `conformance.prod.env`: `PLUREX_CONFORMANCE_VALR_KEY`, `_SECRET`. [Get the PROD key](#get-the-prod-key) View
     access is enough.
   - Command: `./gradlew :plurex-provider-imp-valr:conformance -Pslice=prod-venue`
   - Last result: Not run

2. **`prod-host`**: the host, no order trading.
   - Environment: PROD.
   - Needs: `conformance.prod.env`: `PLUREX_CONFORMANCE_VALR_KEY`, `_SECRET`. [Get the PROD key](#get-the-prod-key) View
     access and Trade.
   - Command: `./gradlew :plurex-provider-imp-valr:conformance -Pslice=prod-host`
   - Last result: Not run

3. **`prod-host-trade`**: the host, orders trading.
   - Environment: PROD.
   - Needs: `conformance.prod.env`: `PLUREX_CONFORMANCE_VALR_KEY`, `_SECRET`. [Get the PROD key](#get-the-prod-key) View
     access and Trade.
   - Command: `./gradlew :plurex-provider-imp-valr:conformance -Pslice=prod-host-trade`
   - Last result: Not run


- `./gradlew :plurex-provider-imp-valr:conformance -Penv=prod` runs every slice whose key is there, and says
  which it left out and why.
- `-Penv=test` and `-Penv=demo` are refused: VALR has no slice there.

### Where each part can be covered

- **The host and the venue:** PROD alone. Each slice says so as its reason for being on production.

### What is open

- **Every slice, on record.** Built and verified against production. No report was kept.
  - Needs: a production key on an account kept for testing. Steps 1 to 3.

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
| `PLUREX_CONFORMANCE_MARKETS` | the suite picks | the markets to check, as `BTC-ZAR-SPOT,BTC-USDT-PERP`, where the slice names none |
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

- `PLUREX_VALR_MISSING_ORDER_ID`, `PLUREX_VALR_BAD_KEY` and `PLUREX_VALR_BAD_SECRET` replace the order ID the
  host has never held and the key no account holds, which a run gives the suite. Each has a default.

## Keys

1. Run `./gradlew :plurex-provider-imp-valr:bootstrapConformance`.
   - It makes `conformance.prod.env` at the repository's root, or adds to the ones that are there.
   - It writes this provider's variables alone, each as `changeme`, under the list that says how its key is had.
   - It never changes a value that is there.
2. Replace `changeme` with the key and the secret, for the slices to be run.

- A variable left as `changeme`, or empty, is not set. A slice that needs it fails before any call is made.
- A variable the shell has already is used in place of the file's, which is how a build server gives a key.
- Git ignores `conformance.*.env`. A key is never committed, and never written in this document.
