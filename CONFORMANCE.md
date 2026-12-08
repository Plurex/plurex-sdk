# Conformance

What a provider plugin (the plugin for one exchange or broker) must do, why the suite is so strict, and how you run it.

## The problem

Every exchange and broker has its own API, and none of them agreed with any other when they wrote it. They differ in the
orders they accept, how you look an order up again, what their streams report and how they handle edge cases. A program
that trades on more than one of them needs a single interface, and something has to stand between that interface and the
differences.

There are two well-known answers, and both leave the caller to deal with the differences.

**CCXT** adapts exchanges that take no part in the effort. Each exchange is a class in one repository, extending one
base class, written and reviewed mostly by one team. To conform, the class must compile against the current base class
and return results of the right shape. A capability flag says a method exists, not how it behaves. A free-form `params`
argument and a raw `info` field carry whatever the unified shape does not.

**FIX** is the opposite arrangement: venues volunteer to speak a shared protocol and maintain their own side of
it. It standardises the wire format, the session and the vocabulary, but not the behaviour. Each venue
publishes its own rules of engagement and certifies each client against its own dialect. Nobody certifies the
venues against a common behaviour.

A program written against either still has to learn each exchange. Neither fell short for lack of effort. What both lack
is one authority with an executable definition of "correct".

| | CCXT | FIX | Plurex |
|---|---|---|---|
| Do venues take part? | No, adapters are written for them | Yes, each implements its own side | No, adapters are written for them |
| Who maintains an adapter? | Mostly the core team, in one repository | The venue | The plugin's author, in a jar of their own |
| What is the contract? | A base class, as it is today | A message standard, plus each venue's rules of engagement | A versioned provider interface and the conformance suite |
| What does "conformant" mean? | Results have the unified shape | Messages are well-formed for that venue | The host behaves as the API says and as it declares |
| How is a difference expressed? | `has` flags, `params`, `info` | Custom tags and per-venue documents | Capability descriptors, and nothing else |
| Who checks, and against what? | The project's tests, per exchange | Each venue, checking clients against its dialect | One suite, checking every plugin against one behaviour |
| What does the caller write? | Per-exchange handling | Per-venue handling | One integration that branches on capabilities |

## What Plurex does

Plurex is in CCXT's position: the venues do not take part, so we and plugin authors maintain the adapters. It adds the
discipline FIX never had: one definition of correct behaviour, written as a suite that runs.

- **The unified API defines behaviour, not only shape.** When an order rests, is refused or trades, it does so as the
  API says, on every execution host.
- **Differences are declared, not hidden.** An execution host says what it supports through capability descriptors. A
  program reads these and branches on them, never on which host it is talking to.
- **The descriptors are a closed vocabulary.** One host may differ from another only in ways a descriptor can express.
  Behaviour that no descriptor fits is not supported, however close it comes.
- **A declaration is a promise the suite checks.** A host must show the full behaviour of each capability it declares,
  and must refuse whatever it does not declare.
- **There is no escape hatch.** There are no pass-through parameters and no raw payloads for a program to rely on.
  Either would let each venue's own dialect back in.

## What it costs

- **The suite is the specification.** What it does not check is undefined, and plugins will diverge there. A
  gap in the suite is a gap in the API.
- **Adding a descriptor is expensive on purpose.** Every descriptor adds a branch to every program. A new one must meet
  three conditions: a program can act on it without knowing the host, the suite can check each of its values, and it is
  worth the branching.
- **Near-misses stay unsupported.** A venue may have a valuable feature that almost fits. Marking it supported anyway
  would make "supported" mean nothing. It waits until the descriptors can express it honestly.
- **The suite is versioned like the interface.** Tightening a check breaks every plugin that passed the looser
  one, so it is a breaking change and is released as one.
- **Venues change without telling anyone.** Passing once does not mean passing for good. A plugin is only as conformant
  as its last run against the real exchange.

## What it buys

You write a program once, against the API and the descriptors, and it works on an execution host you have never seen.
Neither CCXT nor FIX can promise that, and it is the reason the suite is strict.

## The framework

### Environments

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on a separate exchange with its own books, and maybe its own rules.
- What an exchange calls an environment does not decide its kind. What decides it is whether the funds are real and
  where the prices come from.
- A provider reads its environment from `PLUREX_PROVIDER_<PROVIDER>_ENV`: `prod` (the default), `test` or `demo`.
- An environment the exchange does not have is refused when the provider is created, and the refusal names the
  environments it has.
- When a gateway starts, it prints where each provider is pointed.

### Components

- A **component** is a separate part of an exchange, with its own API surface, key or account.
- An exchange with no components is **UNIFORM**: one API, one key and one account. Bybit and VALR are uniform.
- Binance is split into components: `spot`, `usdm`, `coinm`, and `algo`, which is not built.
- The provider for a split exchange reads its components from `PLUREX_PROVIDER_<PROVIDER>_COMPONENTS`.

### Slices

- A **slice** is one run of the suite, fully specified: its name, the host or the venue, the environment, the
  components, whether orders may trade, the kinds of instrument and the scopes, which are groups of checks such as
  `ORDERS` or `STREAMS`.
- A slice expects every check it selects to pass.
- A skip is accepted only if the slice lists it, with a reason. The slice can list a whole class of skip or a single
  check.
- The classes of skip: `NOT_DECLARED`, `NOTHING_TO_CHECK`, `TRADING_OFF`, `SHARED_ACCOUNT`, `NOT_GIVEN`,
  `CIRCUMSTANCE`.
- A slice passes when no check failed and every skip is one the slice accepts.
- A skip the slice does not accept is reported as `UNEXPECTED SKIP`, separately from failures, and it fails the slice.
- Every check has a stable ID, such as `resting-limit-order`. What a report says of a check is as it was.

### A provider's plan

- A **plan** is a provider's list of slices, in the order to run them, together with the parts it names as not built.
- It is declared in the provider's test code, in one file: `<Provider>Conformance.kt`.
- Coverage is the union of the slices: a check is covered when a slice that expects it has passed it, in any
  environment.
- Coverage is counted for each check, for the host and the venue, and for each component or kind of instrument.

### The overall status

- **Fully covered:** every check that applies has passed in at least one slice, and no slice's last run failed.
- **Gaps:** anything else. Each gap names one thing that would close it, and counts the checks it affects by target,
  component and scope:
  - a part not built, which the plan declares by name with its reason;
  - a slice whose last run failed, or skipped a check unexpectedly;
  - the slices with no recorded run, grouped where they need the same thing to run, such as a key;
  - the checks that no slice covers.
- A check that the provider's declarations rule out does not apply, and is not a gap.
- A check that was merely not run is a gap.

### Non-production first

- Run conformance off production wherever you can: DEMO before TEST, either of them before PROD, and PROD only as the
  last resort or as an optional confirmation.
- Production keys for every host and kind of market are hard to come by. Test funds are not.
- Each part of an exchange's API is covered in a non-production environment, wherever such an environment can cover it.
- Where both DEMO and TEST can cover something, DEMO is preferred, because it has production's rules and filters.
- A slice on PROD must say why it is there. The kit refuses one that does not.
- A venue's market data is public and needs no key, so a venue's slice on PROD costs nothing.
- A host's slice on PROD that repeats what DEMO or TEST covers is a **confirmation**. It is optional, counts toward no
  coverage, and is not a gap when it is not run.
- To be fully covered, a provider needs nothing on PROD that another environment can cover.

### Keys

- Keys are kept in three files at the root of the repository, one for each environment: `conformance.test.env`,
  `conformance.demo.env`, `conformance.prod.env`.
- Git ignores them. Nothing reads `local.properties`.
- The file a key is in sets its environment; the name does not. A key is `PLUREX_CONFORMANCE_<PROVIDER>_KEY` and
  `_SECRET`.
- A key for one component is `PLUREX_CONFORMANCE_<PROVIDER>_<COMPONENT>_KEY` and `_SECRET`. It is used in preference to
  the provider's plain key.
- `./gradlew :plurex-provider-imp-<provider>:bootstrapConformance` creates the files, or adds to them:
  - only that provider's variables, for each environment it has, each set to `changeme`;
  - above them, as a comment, the list of how to get the key;
  - it never changes a value that is already there, and never prints a value.
- `./gradlew bootstrapConformance` does it for every provider. The order makes no difference to the result.
- A variable that is absent, empty or `changeme` counts as not set.
- A variable set in the process's environment is used in place of the file's. This is how a build server supplies one.
- A file may also hold the run settings below.
- Each provider's key names and "Get the key" list come from one place: its `ProviderKeys` in
  `<Provider>Conformance.kt`. The run, the comments in the files and the provider's `CONFORMANCE.md` are all made from
  it.

### Running

| Command | What it does |
|---|---|
| `./gradlew :plurex-provider-imp-<provider>:conformance` | prints the plan: the status, the gaps, the coverage, each slice's last result and how to get each key. Runs nothing |
| `... :conformance -Pslice=<name>` | runs one slice. If its key is not set, fails before making any call, and names the file and the variables |
| `... :conformance -Penv=<prod\|test\|demo>` | runs every slice of that environment whose key is set, and says which it left out and why |
| `./gradlew conformanceStatus` | prints the table of [the providers' status](#the-providers-status) |

- A slice sets the provider's environment and components, and whether orders may trade. Nothing defaults to production,
  and nothing trades unless the slice says so.
- `./gradlew check` and CI do not run any slice.

### Reports

- `<module>/build/reports/conformance/<slice>.txt`: the slice's verdict, then the suite's report. Not committed.
- `<module>/conformance/<slice>.tsv`: the slice's last result, with each check's ID and its outcome. Committed, so the
  plan shows the same on every checkout.
- `<module>/build/reports/conformance/plan.md`: the plan as printed.

### Run settings

| Variable | Default | Effect |
|---|---|---|
| `PLUREX_CONFORMANCE_EXCLUSIVE` | `true` | `false`: the account is shared, so only the run's own orders are cancelled |
| `PLUREX_CONFORMANCE_MARKETS` | the suite picks | the markets to check, where the slice names none |
| `PLUREX_CONFORMANCE_SCOPES` | every scope the slice has | fewer scopes. A run with fewer scopes is not kept as the slice's result |
| `PLUREX_CONFORMANCE_ALLOW_POSITIONS` | `false` | `true` lets the run start on an account that holds a position |
| `PLUREX_CONFORMANCE_PATIENCE_SECONDS` | `5` | how long a check waits for the exchange to show the result of a request |
| `PLUREX_CONFORMANCE_PAUSE_MILLIS` | `0` | the wait between checks |

- A venue's slice reads `PLUREX_VENUE_CONFORMANCE_MARKETS`, `_SCOPES`, `_PATIENCE_SECONDS`, `_QUIET_SECONDS` and
  `_PAUSE_MILLIS`.
- The full list:
  [`SliceRuns`](plurex-provider-conformance/src/testFixtures/kotlin/io/plurex/sdk/conformance/live/SliceRun.kt).

## The providers' status

| Provider | Conformance status | Its plan, runs and gaps |
|---|---|---|
| `binance` | **Gaps** | [plurex-provider-imp-binance/CONFORMANCE.md](plurex-provider-imp-binance/CONFORMANCE.md) |
| `bybit` | **Gaps** | [plurex-provider-imp-bybit/CONFORMANCE.md](plurex-provider-imp-bybit/CONFORMANCE.md) |
| `valr` | **Gaps** | [plurex-provider-imp-valr/CONFORMANCE.md](plurex-provider-imp-valr/CONFORMANCE.md) |

- The table is the output of `./gradlew conformanceStatus`, which prints each provider's plan and takes each provider's
  status from it. It runs nothing against an exchange. Paste the output here when a slice's result changes.
- As of 2026-12-03.

## Where we fall short today

As of 0.3.1, the code does not yet do everything this page says. Each of these is a gap to close, not a change
of mind.

- **Only undeclared reads are checked for refusal.** The suite tries every read and stream a host does not declare, and
  expects `NOT_SUPPORTED`. It tries no undeclared command (a cancel variant, a setting change, a client order ID, an
  order type, a time in force or post only), because a host that wrongly accepted one would change the account. Position
  effect and reduce only are the exceptions. The plugins here refuse these through the shared helpers in
  `plurex-provider`, but nothing makes a plugin use them, and the gateway itself refuses nothing.
- **Some declarations are never exercised.** No check submits a post only order or a trigger market order. Limit orders
  that are fill or kill or immediate or cancel are used only to make an order trade.
- **The suite's own report says "conforms" whatever was skipped.** `Conformance.assess` says "conforms" when nothing
  failed. A slice is stricter: it fails on a skip it does not accept, and the overall status counts a check that never
  passed as a gap. A run made without a slice gets only the looser verdict.
- **The record of what was run is only as good as the last paste.** A slice's last result is kept in the module and the
  plan reads it, so there is a record of what passed where and when. Nothing checks that a kept result came from the
  code as it now stands, and the tables in the `CONFORMANCE.md` files are pasted by hand.
- **Runs against a real exchange are manual.** Nothing schedules a slice, and CI runs none.
- **Not every plugin is run against an in-memory exchange.** CI runs the suite against in-memory exchanges for the hosts
  and venues of Bybit and VALR. Binance has none, for its host or its venue.
- **There is a small escape hatch outward.** Errors, rejections and the `Other` cases carry the host's own error code
  and text. They are meant for a person, but nothing stops a program from basing decisions on them.
- **The suite is not versioned as a contract.** Each pull request is checked for breaking the gRPC API, but nothing
  checks it for breaking the provider interface. A tightened check is released like any other change.

## Adding a provider

1. Copy [`CONFORMANCE_TEMPLATE.md`](plurex-provider-conformance/CONFORMANCE_TEMPLATE.md) to the provider's module
   as `CONFORMANCE.md`.
2. Have the provider read `ProviderSettings`, take its environment from `ProviderEnvironment.from`, and implement
   `ProviderTargeted` to say where it is pointed.
3. Declare the plan in the module's test code, in `<Provider>Conformance.kt`:
   - its slices, in run order, non-production first;
   - its `ProviderKeys`, one for each environment it has a key in;
   - the code that turns a slice into a run of the suite on its host and its venue.
4. Add a short `<Provider>LiveConformanceTest` that only calls `SliceRuns.run` with the plan.
5. Add the module's name to `liveProviders` in the root `build.gradle.kts`. That gives it the two Gradle tasks,
   `conformance` and `bootstrapConformance`.
6. Print the plan, and paste its status, gaps, tables and key lists into the provider's `CONFORMANCE.md`.
7. Add the provider's row to [the providers' status](#the-providers-status).
