# Conformance

What a provider plugin is held to, why the suite is as strict as it is, and how it is run.

## The problem

Every exchange and broker has its own API, and none of them agreed with any other when they wrote it. They
differ in the orders they accept, how an order is found again, what their streams report and what happens at
the edges. A program that trades on more than one of them wants a single interface, and something has to stand
between that interface and the differences.

There are two well-known answers, and both leave the differences with the caller.

**CCXT** adapts exchanges that take no part in the effort. Each exchange is a class in one repository,
extending one base class, written and reviewed largely by one team. Conformance means that the class compiles
against today's base and that what it returns has the right shape. A capability flag says a method exists, not
how it behaves; a free-form `params` argument and a raw `info` field carry whatever the unified shape does not.

**FIX** is the opposite arrangement: venues volunteer to speak a shared protocol and maintain their own side of
it. It standardises the wire format, the session and the vocabulary, but not the behaviour. Each venue
publishes its own rules of engagement and certifies each client against its own dialect. Nobody certifies the
venues against a common behaviour.

A program written against either still learns each exchange. Neither failed for lack of effort. Both lack one
authority with an executable definition of "correct".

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

Plurex is in CCXT's position: the venues do not take part, so the adapters are ours and plugin authors' to
maintain. It takes the discipline FIX never had: one definition of correct behaviour, written as a suite that
runs.

- **The unified API defines behaviour, not only shape.** An order that rests, is refused or trades does so in
  the way the API says, on every execution host.
- **Differences are declared, not hidden.** An execution host says what it supports through capability
  descriptors, and a program reads them and branches on them. It never branches on which host it is talking to.
- **The descriptors are a closed vocabulary.** A host may differ from another only in ways a descriptor can
  express. Behaviour that does not fit one is not supported, however close it comes.
- **A declaration is a promise the suite checks.** Whatever a host declares is held to the full behaviour of
  that capability, and whatever it does not declare must be refused.
- **There is no escape hatch.** No pass-through parameters and no raw payloads for a program to lean on. Either
  would bring the per-venue dialect back by another door.

## What it costs

- **The suite is the specification.** What it does not check is undefined, and plugins will diverge there. A
  gap in the suite is a gap in the API.
- **Adding a descriptor is expensive on purpose.** Every descriptor is another branch for every program. A new
  one has to pass three tests: a program can act on it without knowing the host, the suite can check every value
  of it, and it is worth the branching.
- **Near-misses stay unsupported.** A venue will have a valuable feature that almost fits. Marking it supported
  anyway is how "supported" stops meaning anything. It waits until the descriptors can say it honestly.
- **The suite is versioned like the interface.** Tightening a check breaks every plugin that passed the looser
  one, so it is a breaking change and is released as one.
- **Venues change without telling anyone.** Passing once is not passing for good. A plugin is only as conformant
  as its last run against the real exchange.

## What it buys

A program is written once, against the API and the descriptors, and it works on an execution host its author
has never seen. That is the thing neither CCXT nor FIX can promise, and it is the reason the suite is strict.

## The framework

### Environments

- **PROD:** real funds.
- **DEMO:** pretend funds, with production's prices, books and rules.
- **TEST:** pretend funds, on an exchange apart with books, and maybe rules, of its own.
- The exchange's own name for an environment does not decide its kind. What its funds are and where its prices
  come from does.
- A provider reads its environment from `PLUREX_PROVIDER_<PROVIDER>_ENV`: `prod` (the default), `test` or `demo`.
- An environment the exchange does not have is refused when the provider is made, naming the ones it has.
- A gateway prints where each provider is pointed when it starts.

### Components

- A **component** is a part of an exchange that is structurally apart: a surface, a key or an account of its own.
- An exchange with none is **UNIFORM**: one API, one key and one account. Bybit and VALR are.
- Binance is split: `spot`, `usdm`, `coinm`, and `algo`, which is not built.
- A split provider reads its components from `PLUREX_PROVIDER_<PROVIDER>_COMPONENTS`.

### Slices

- A **slice** is one run of the suite, stated in full: its name, the host or the venue, the environment, the
  components, whether orders trade, the kinds of instrument and the scopes.
- A slice expects every check it selects to pass.
- A skip is accepted only where the slice names it, with a reason: by its class, or by the check.
- The classes of skip: `NOT_DECLARED`, `NOTHING_TO_CHECK`, `TRADING_OFF`, `SHARED_ACCOUNT`, `NOT_GIVEN`,
  `CIRCUMSTANCE`.
- A slice passes when no check failed and no check was skipped beyond what it accepts.
- A skip the slice does not accept is reported as `UNEXPECTED SKIP`, apart from a failure, and fails the slice.
- Every check has a stable ID, as `resting-limit-order`. What a report says of a check is as it was.

### A provider's plan

- A **plan** is a provider's list of slices, in the order to run them, with the parts it names as not built.
- It is declared in the provider's test code, in one file: `<Provider>Conformance.kt`.
- Coverage is the union of the slices: a check is covered when a slice that expects it has passed it, in any
  environment.
- Coverage is counted for each check, for the host and the venue, and for each component or kind of instrument.

### The overall status

- **Fully covered:** every check that applies has passed in at least one slice, and no slice's last run failed.
- **Gaps:** anything else. There is one gap for each thing that would close it, with the checks behind it
  counted by target, component and scope:
  - a part not built, which the plan declares by name with its reason;
  - a slice whose last run failed, or skipped a check unexpectedly;
  - the slices not run on record, together where the same thing is needed to run them, such as a key;
  - the checks covered by no slice.
- A check the provider's declarations rule out does not apply, and is no gap.
- A check that was merely not run is a gap.

### Non-production first

- Conformance is run off production wherever it can be: DEMO before TEST, either before PROD, and PROD only as the last
  resort or as an optional confirmation.
- Production keys for every host and kind of market are hard to come by. Test funds are not.
- A part of the surface is given to the least-production environment that can cover it.
- DEMO is preferred to TEST where both can: it has production's rules and filters.
- A slice on PROD says why it is there. The kit refuses one that does not.
- A venue's market data is public and takes no key, so a venue's slice on PROD costs nothing.
- A host's slice on PROD that repeats what DEMO or TEST covers is a **confirmation**: optional, counted toward no
  coverage, and no gap when it is not run.
- Fully covered requires nothing on PROD where another environment can cover it.

### Keys

- Keys are kept in three files at the repository's root, one to an environment: `conformance.test.env`,
  `conformance.demo.env`, `conformance.prod.env`.
- Git ignores them. `local.properties` is read by nothing.
- The environment is the file, not the name: a key is `PLUREX_CONFORMANCE_<PROVIDER>_KEY` and `_SECRET`.
- A key of one component is `PLUREX_CONFORMANCE_<PROVIDER>_<COMPONENT>_KEY` and `_SECRET`, and is used before the
  provider's plain one.
- `./gradlew :plurex-provider-imp-<provider>:bootstrapConformance` makes the files, or adds to them:
  - that provider's variables alone, for each environment it has, each as `changeme`;
  - above them, as a comment, the list of how the key is had;
  - never a change to a value that is there, and never a value printed.
- `./gradlew bootstrapConformance` does it for every provider. The order makes no difference to the result.
- A variable that is absent, empty or `changeme` is not set.
- A variable the process's environment has is used in place of the file's, which is how a build server gives one.
- A file may also hold the run settings below.
- Each provider's key names and "Get the key" list have one source, its `ProviderKeys` in `<Provider>Conformance.kt`:
  the run, the file's comments and the provider's `CONFORMANCE.md` are all made from it.

### Running

| Command | What it does |
|---|---|
| `./gradlew :plurex-provider-imp-<provider>:conformance` | prints the plan: the status, the gaps, the coverage, each slice's last result and how each key is had. Runs nothing |
| `... :conformance -Pslice=<name>` | runs one slice. Fails before any call when its key is not set, naming the file and the variables |
| `... :conformance -Penv=<prod\|test\|demo>` | runs every slice of that environment whose key is set, and says which it left out and why |
| `./gradlew conformanceStatus` | prints the table of [the providers' status](#the-providers-status) |

- A slice sets the provider's environment and components, and whether orders trade. Nothing defaults to
  production, and nothing trades unless the slice says so.
- `./gradlew check` and CI run no slice.

### Reports

- `<module>/build/reports/conformance/<slice>.txt`: the slice's verdict, then the suite's report. Not committed.
- `<module>/conformance/<slice>.tsv`: the slice's last result, each check's ID and what became of it. Committed,
  so the plan says the same on every checkout.
- `<module>/build/reports/conformance/plan.md`: the plan as printed.

### Run settings

| Variable | Default | Effect |
|---|---|---|
| `PLUREX_CONFORMANCE_EXCLUSIVE` | `true` | `false`: the account is shared, so only the run's own orders are cancelled |
| `PLUREX_CONFORMANCE_MARKETS` | the suite picks | the markets to check, where the slice names none |
| `PLUREX_CONFORMANCE_SCOPES` | every scope the slice has | fewer scopes: such a run is not kept as the slice's result |
| `PLUREX_CONFORMANCE_ALLOW_POSITIONS` | `false` | `true` lets the run start on an account that holds a position |
| `PLUREX_CONFORMANCE_PATIENCE_SECONDS` | `5` | how long a check waits for the exchange to show what it was told |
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

- The table is the output of `./gradlew conformanceStatus`, which prints each provider's plan and takes its
  status. It runs nothing against an exchange. Paste it here when a slice's result changes.
- As of 2026-12-03.

## Where we fall short today

As of 0.3.1, the code does not yet do everything this page says. Each of these is a gap to close, not a change
of mind.

- **Only undeclared reads are held to refusal.** The suite tries every read and stream a host does not declare
  and expects `NOT_SUPPORTED`. It tries no undeclared command, because one a host wrongly took would change the
  account: not a cancel variant, a setting change, a client order ID, an order type, a time in force or post
  only. Position effect and reduce only are the exceptions. The plugins here refuse these through the shared
  helpers in `plurex-provider`, but nothing makes a plugin use them, and the gateway refuses nothing itself.
- **Some declarations are never exercised.** No check submits a post only order or a trigger market order, and
  a limit order that is fill or kill or immediate or cancel is used only as a way to make an order trade.
- **The suite's own report still conforms whatever was skipped.** `Conformance.assess` says "conforms" when
  nothing failed. A slice is stricter: it fails on a skip it does not accept, and the overall status counts a
  check that never passed as a gap. A run made without a slice has only the looser word.
- **The record of what was run is as good as the last paste.** A slice's last result is kept in the module and
  the plan reads it, so there is a record of what passed where and when. Nothing checks that a kept result is of
  the code as it now stands, and the tables in the `CONFORMANCE.md` files are pasted by hand.
- **Runs against a real exchange are manual.** Nothing schedules a slice, and CI runs none.
- **Not every plugin is run against an exchange in memory.** CI runs the suite against exchanges held in memory
  for Bybit's and VALR's hosts and venues. Binance has none, for its host or its venue.
- **There is a small escape hatch outward.** Errors, rejections and the `Other` cases carry the host's own code
  and words. They are meant for a person, and nothing stops a program deciding by them.
- **The suite is not versioned as a contract.** A pull request is checked for breaking the gRPC API. Nothing
  checks it for breaking the provider interface, and a tightened check is released like any other change.

## Adding a provider

1. Copy [`CONFORMANCE_TEMPLATE.md`](plurex-provider-conformance/CONFORMANCE_TEMPLATE.md) to the provider's module
   as `CONFORMANCE.md`.
2. Have the provider read `ProviderSettings`, take its environment from `ProviderEnvironment.from`, and say where
   it is pointed as a `ProviderTargeted`.
3. Declare the plan in the module's test code, as `<Provider>Conformance.kt`:
   - its slices, in run order, non-production first;
   - its `ProviderKeys`, one for each environment it has a key in;
   - the glue from a slice to a run of the suite on its host and its venue.
4. Add a thin `<Provider>LiveConformanceTest` that calls `SliceRuns.run` with it.
5. Add the module's name to `liveProviders` in the root `build.gradle.kts`. That gives it the two Gradle tasks,
   `conformance` and `bootstrapConformance`.
6. Print the plan, and paste its status, gaps, tables and key lists into the provider's `CONFORMANCE.md`.
7. Add its row to [the providers' status](#the-providers-status).
