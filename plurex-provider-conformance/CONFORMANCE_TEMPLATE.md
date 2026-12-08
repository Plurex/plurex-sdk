# <Exchange>: conformance

<!-- This is the layout every provider's CONFORMANCE.md follows. Copy it into the provider's module and fill it in.
     Write facts as bullets and tables, one fact to a line. Say what is, not how it came to be. The status, its gaps,
     the two tables and each "Get the key" list are the plan's output, printed by ./gradlew
     :plurex-provider-imp-<provider>:conformance. Paste them in, and write none of them by hand. -->

The provider plugin for <Exchange>. Its provider, host and venue all have the ID `<id>`.

## Conformance status

**<Fully covered | Gaps>**

- **<target, component, scope>:** <the gap, and why: no slice covers it; a slice not yet run covers it, and what that
  slice needs; a slice failed it or skipped it unexpectedly; or it is not built>

## Environments

| ENV | <Exchange>'s name for it | CONFORMANCE_STATUS |
|---|---|---|
| DEMO | <its name> | **<Verified, Partly verified or Not run>**: <which parts, and when> |
| TEST | <its name> | |
| PROD | <its name> | |

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on a separate exchange with its own books, and maybe its own rules.
- One row for each environment the exchange has, and no others. What the exchange calls an environment does not decide
  its kind.

Components: **<UNIFORM | split>**. <One line: why.>

<!-- If the exchange is split into components, a table: Component | What sets it apart | Its name in the provider's
     `components` setting. -->

## <ENV>: <the exchange's name for it>

<!-- One section for each environment, with non-production first. Put no result and no command in these sections. -->

- **What it is:** <one line>
- **REST:** <host>
- **Streams:** <host>

<!-- If the exchange is split, the endpoints as a table, with one row for each component. -->

### Get the <ENV> key
1. <The page to open, as a link, and the account or login it asks for.>
1. <The page to open, as a link, and the account or login it asks.>
2. <What to choose: the key type, the permissions to tick and the ones never to tick, the IP restriction.>
3. <How the account is funded, and into which wallet.>
4. Run `./gradlew :plurex-provider-imp-<provider>:bootstrapConformance`, then put the key and its secret in
   `conformance.<env>.env`, as `PLUREX_CONFORMANCE_<PROVIDER>_KEY` and `PLUREX_CONFORMANCE_<PROVIDER>_SECRET`.

<!-- Each line is confirmed on the exchange's own pages, or says "not confirmed". -->

## Conformance
Run conformance off production wherever you can: DEMO before TEST, either of them before PROD, and PROD only as the last
resort or as an optional confirmation.
resort or as an optional confirmation.

<!-- Paste the coverage table and the slice table from the plan's output. -->

### The steps

<!-- One step for each slice, in the order they run: non-production first, trading off before trading on, PROD last. A
     PROD step says that it is the last resort, or an optional confirmation. -->

1. **`<slice>`**: <what it covers>
   - Needs `<the variables>` in `conformance.<env>.env`. [Get the <ENV> key](#get-the-env-key)
   - Needs: `conformance.<env>.env`: `<the variables>`. [Get the <ENV> key](#get-the-env-key)
   - Command: `./gradlew :plurex-provider-imp-<provider>:conformance -Pslice=<slice>`
   - Last result: <the slice table's, with its date, or Not run>

### Where each part can be covered

- **<part>:** <the environments that can cover it, and why not the others>

### What is open
- **<what is open>.** <why it is open, what it needs, and which step closes it>
- **<what>.** <why, what it needs, and which step closes it>

## Every host run

- It cancels every open order on the account before, during and after the run.
- It will not start on an account that holds a position. It closes no position, and it fails if the positions at the end
  differ from those at the start.
- No order trades unless the slice is a `-trade` slice. Otherwise every order rests at a price a fifth away from the top
  of the book, and is then cancelled.
- In a `-trade` slice, orders trade at the smallest size allowed, and what they buy or sell is traded back. The cost is
  the spread and the fees.
- Never give a key withdrawal permission.
- A key never has withdrawal permission.
- The slice with trading off is run before its `-trade` twin.

## Run settings
Each is optional. Set it in the shell, or in the environment's `conformance.<env>.env`.
Each is optional, and is set in the shell or in the environment's `conformance.<env>.env`.

| Variable | Default | Effect |
|---|---|---|
| `PLUREX_CONFORMANCE_EXCLUSIVE` | `true` | `false`: the account is shared, so the run cancels only its own orders. The checks that cancel every order are then skipped, and no slice accepts those skips |
| `PLUREX_CONFORMANCE_MARKETS` | the suite picks | the markets to check when the slice names none, such as `BTC-USDT-SPOT,BTC-USDT-PERP` |
| `PLUREX_CONFORMANCE_SCOPES` | every scope the slice has | fewer scopes. The report of such a run is written as `<slice>-narrowed.txt`, and is not kept as the slice's result |
| `PLUREX_CONFORMANCE_ALLOW_POSITIONS` | `false` | `true` lets the run start on an account that holds a position |
| `PLUREX_CONFORMANCE_PATIENCE_SECONDS` | `5` | how long a check waits for the exchange to show the effect of a request |
| `PLUREX_CONFORMANCE_PAUSE_MILLIS` | `0` | the wait between checks |
- The slice decides whether orders trade. `PLUREX_CONFORMANCE_TRADE` is not read.
- A venue's slice reads `PLUREX_VENUE_CONFORMANCE_MARKETS`, `_SCOPES`, `_PATIENCE_SECONDS`, `_QUIET_SECONDS` and
  `_PAUSE_MILLIS`, for the same purposes.
  `_PAUSE_MILLIS`, to the same ends.
- The full list:
- Reports are written to `build/reports/conformance/<slice>.txt` in this module, and are not committed.
- Results are written to `conformance/<slice>.tsv` in this module, and are committed: the plan reads each slice's last
  result from its file.
- Results: `conformance/<slice>.tsv` in this module. Committed: the plan reads each slice's last result from it.

## Keys

   - It creates the file of each environment the provider has, at the root of the repository, or adds to the files
     already there.
   - It writes only this provider's variables, each set to `changeme`, under the list that says how to get its key.
   - It never changes a value that is already there.
2. For each slice you will run, replace `changeme` with the key and the secret.
2. Replace `changeme` with the key and the secret, for the slices to be run.
- A variable left as `changeme`, or left empty, counts as not set. A slice that needs it fails before it makes any call.
- A variable already set in the shell is used in place of the one in the file. This is how a build server supplies a
  key.
- A variable the shell has already is used in place of the file's, which is how a build server gives a key.
- Git ignores `conformance.*.env`. A key is never committed, and never written in this document.
