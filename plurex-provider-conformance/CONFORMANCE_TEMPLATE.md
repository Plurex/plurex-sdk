# <Exchange>: conformance

<!-- The shape every provider's CONFORMANCE.md has. Copy it to the provider's module and fill it in.
     Facts as bullets and tables, one fact to a line. What is, not how it came to be.
     The status, its gaps, the two tables and each "Get the key" list are the plan's own output:
     ./gradlew :plurex-provider-imp-<provider>:conformance prints them. Paste them; write none by hand. -->

The provider plugin for <Exchange>: provider, host and venue `<id>`.

## Conformance status

**<Fully covered | Gaps>**

- **<target, component, scope>:** <the gap, and why: covered by no slice; covered by a slice not run, and what it
  needs; failed or skipped unexpectedly in a slice; or not built>

## Environments

| ENV | <Exchange>'s name for it | CONFORMANCE_STATUS |
|---|---|---|
| DEMO | <its name> | **<Verified, Partly verified or Not run>**: <of what, and when> |
| TEST | <its name> | |
| PROD | <its name> | |

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on an exchange apart with books, and maybe rules, of its own.
- A row for each environment the exchange has, and no other. The exchange's own name does not decide the kind.

Components: **<UNIFORM | split>**. <One line: why.>

<!-- Where split, a table: Component | What sets it apart | Its name in the provider's `components` setting. -->

## <ENV>: <the exchange's name for it>

<!-- One section for each environment, non-production first. No result and no command here. -->

- **What it is:** <one line>
- **REST:** <host>
- **Streams:** <host>

<!-- Where split, the endpoints as a table, a row to a component. -->

### Get the <ENV> key

1. <The page to open, as a link, and the account or login it asks.>
2. <What to choose: the key type, the permissions to tick and the ones never to tick, the IP restriction.>
3. <How the account is funded, and into which wallet.>
4. Run `./gradlew :plurex-provider-imp-<provider>:bootstrapConformance`, then put the key and its secret in
   `conformance.<env>.env`, as `PLUREX_CONFORMANCE_<PROVIDER>_KEY` and `PLUREX_CONFORMANCE_<PROVIDER>_SECRET`.

<!-- Each line is confirmed on the exchange's own pages, or says "not confirmed". -->

## Conformance

Conformance is run off production wherever it can be: DEMO before TEST, either before PROD, and PROD only as the last
resort or as an optional confirmation.

<!-- The coverage table and the slice table, pasted from the plan's output. -->

### The steps

<!-- One step to a slice, in run order: non-production first, trading off before on, PROD last.
     A PROD step says it is the last resort, or an optional confirmation. -->

1. **`<slice>`**: <what it covers>
   - Environment: <ENV, and its components where split>
   - Needs: `conformance.<env>.env`: `<the variables>`. [Get the <ENV> key](#get-the-env-key)
   - Command: `./gradlew :plurex-provider-imp-<provider>:conformance -Pslice=<slice>`
   - Last result: <the slice table's, with its date, or Not run>

### Where each part can be covered

- **<part>:** <the environments that can cover it, and why not the others>

### What is open

- **<what>.** <why, what it needs, and which step closes it>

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
| `PLUREX_CONFORMANCE_MARKETS` | the suite picks | the markets to check, as `BTC-USDT-SPOT,BTC-USDT-PERP`, where the slice names none |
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

## Keys

1. Run `./gradlew :plurex-provider-imp-<provider>:bootstrapConformance`.
   - It makes the file of each environment the provider has at the repository's root, or adds to the ones that are
     there.
   - It writes this provider's variables alone, each as `changeme`, under the list that says how its key is had.
   - It never changes a value that is there.
2. Replace `changeme` with the key and the secret, for the slices to be run.

- A variable left as `changeme`, or empty, is not set. A slice that needs it fails before any call is made.
- A variable the shell has already is used in place of the file's, which is how a build server gives a key.
- Git ignores `conformance.*.env`. A key is never committed, and never written in this document.
