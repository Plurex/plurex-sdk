# plurex-gateway-api

The contract, as `.proto` files under `src/main/proto`. It is the source of truth: a client in any language is
generated from it, and the Kotlin in this repository is too.

## `plurex.execution.hosts.v1`

Trading on execution hosts: the places an order is executed, an exchange or a paper one. It is what a gateway
serves to the programs that use it. It mirrors the public REST API of the Plurex platform,
operation for operation and model for model, so that what is learned on one holds on the other.

| Service | Is | Credential |
|---|---|---|
| `HostService` | the hosts a gateway trades on, and each one's markets and order rules | none |
| `AccountService` | reading and trading one account on its host | that account's credential |

Where it differs from the REST API, and why:

- **An account is called with its own credential, which you keep.** There is no connection to Plurex that is
  granted access to accounts. A `Credential` is a key and the provider it is held with. It travels in the
  call's metadata, serialized, under `plurex-credential-bin`, and never in a message.
- **A credential names its provider.** A provider is who a key is held with, and is an ID and nothing more:
  `bybit` is one. A host says which provider's credentials its accounts are called with, in `Host.provider_id`,
  and a provider has at most one host. So no request has a host ID or an account ID, and a call goes to the
  host of its credential's provider, by that alone.
- **A paper key is a kind of its own.** A paper host has an ID of its own (`bybit-paper` beside `bybit`), is a
  provider of its own, and takes a `PaperApiKey` where an exchange's host takes an `ApiKey`. Both are a key and a
  secret, an exchange's with a passphrase where it has one, and a paper key starts `plxp_`. So a program moves from
  paper to live by changing its credential, and an exchange's key is not sent to a paper host by mistake: a gateway
  refuses a credential of a kind its host does not take, before it sends anything anywhere.
- **No account administration.** Connecting, creating, renaming and deleting accounts are not here. Funding
  a paper account is in a contract of its own, below. A host says which kinds of credential it takes.
- **A stream is a server stream.** It has no `Ended` message: a stream that stops ends with a gRPC status. It
  needs no keepalive message either.
- **An error is a gRPC status** with an `ErrorDetail` in its details: a `code`, a `message` for a person, the
  host's own code and words where it gave them, and a list of `issues` where the error can name each fault. A
  code is a string, one of those listed in `errors.proto` with the gRPC status each comes with.
- **No envelopes.** Every call has its own request and response message, which can gain fields.

Where and whether a host's market trades:

- **A host's market names the venue it trades on**, in `Market.venue_id`, and a host names the venues its
  markets trade on, in `Host.venue_ids`. That venue's market of the same instrument is where the market's data
  is read: its book is the one an order joins. An exchange's host names the exchange's own venue, a paper host
  its model's, and a broker's can name several, some of them another provider's.
- **The venue is stated, and never inferred** from a host and a venue having one name. A gateway lists a venue
  only where that venue's plugin is mounted, and the ID says where the market trades either way.
- **It does not say what an account is marked at or what it pays in funding.** A venue reports a mark price and
  a funding rate; what a host applies to an account is the host's to say.
- **A host's market has a status**, which is the host's word on whether it takes orders on the market: open,
  closing only, closed, or the host's own description of a state that is none of those, which is never read as
  open. A market is listed whatever its status. Whether the market is trading on its venue is the venue's
  market's status, of another set.

Still to come: what only a gateway has, such as its providers.

## `plurex.execution.venues.v1`

Market data from execution venues: the places markets trade and prices form. It is a contract in draft. The
gateway serves it for the venues its provider plugins add: Binance's, Bybit's and VALR's plugins each add
their exchange's.

| Service | Is | Credential |
|---|---|---|
| `VenueService` | the venues a gateway reads, each one's markets, and what each venue reports of them | the venue's, where it takes one |

- **A venue is not a host.** What a venue has is the same for everyone: what is trading and at what price.
  Accounts and orders are a host's. One exchange is often both, and they are still two things. A host's market
  names the venue it trades on, and the instrument is the same on both.
- **Nothing is kept.** A read is a request to the venue, converted. A stream is one connection to the venue,
  converted, opened when the stream is and closed with it.
- **A stream's markets are named when it is opened** and do not change: other markets are another stream. So
  there is nothing to send once a stream is open.
- **Every stream is a reset, then updates, on every venue.** A reset is a market's whole state and comes first
  for each market; an update is each change after it; a reset can come again at any time and replaces what was
  held. A book's update is the levels that changed, each with its new total size, where zero removes the level.
  Every other value is whole in every message. There is no other message, and no keepalive.
- **A stream that ends does not connect again.** It ends with a gRPC status, as an account's does. Open another,
  which starts with a reset.
- **There is no ticker.** A price of one kind, the best bid and ask, the statistics, the indicative funding and
  the open interest are each a value of their own, read and streamed on their own, with their own times.
- **A value the venue does not report is absent**, never zero and never made from another.
- **A venue and each market say what they have**: which reads and which streams, whether each is the venue's own
  or made by the gateway from something the venue has, and on what terms. A call a market does not have is
  refused before anything is sent.
- **A market has a status**, which is the venue's word on whether it is trading, and a perpetual has its funding
  terms, so that a rate can be compared with another venue's. Whether a host takes orders on the market is the
  status of that host's market.
- **A venue says whether it takes a credential**, of which provider, and whether one is required. It is the
  `Credential` that names that provider, carried as an account call's is: a venue and a host that name one
  provider take the same key.

## `plurex.paper.v1`

What a paper account has that an exchange's account does not. It is a contract of its own, so that
`plurex.execution.hosts.v1` stays what every host does and what the conformance suite holds a host to.

| Service | Is | Credential |
|---|---|---|
| `PaperAccountService` | a paper account's simulated funds put in and taken out, and the fees it is charged | that account's `PaperApiKey` |

- **It is called as `AccountService` is**: with the account's credential in the call's metadata, and no host
  ID or account ID in a request. It uses that contract's `Instrument`, `AssetValue`, `Wallet` and error codes.
- **It is served where paper hosts are**: by the Plurex cloud, and by a gateway for the paper hosts it offers.
  A call with an exchange's `ApiKey` is refused with `INVALID_CREDENTIAL`.
- **A deposit and a withdrawal answer with the wallet as they left it**, and appear in the account's
  transactions as `DEPOSIT` and `WITHDRAWAL`.
- **Fees are tiers**: a host offers a list, each with default rates and rates for the markets a pattern
  matches, and an account is on one. A rate is a percentage of the value traded.
- **Making and deleting a paper account are not here.** A key is issued for an account that exists.

## How the contract is written

- `buf lint` with the standard rules, and `buf format`. A change that breaks a client of what `main` publishes
  fails the build: adding a field, an enum value, a `oneof` member or a call is not one; removing or renaming
  any of them is.
- **`optional` means the value can be absent**, and the field's comment says when. A field without it is always
  set. That holds for messages too, where proto3 does not need the word.
- **What must be so is written as a rule**, in [protovalidate](https://protovalidate.com)'s annotations, beside
  the field it binds. See [The rules](#the-rules).
- **An enum's zero value is never sent.** A client treats it, and any value added after it was built, as one
  it does not know.
- **A type with variants is one message with a `oneof`.** Each variant is a nested message, empty if it carries
  nothing, so that it can gain fields. What every variant shares sits beside the `oneof`. A `oneof` that is not
  set is a variant the client does not know, which it skips.
- **A request's variants** are a `oneof` named `query`, or `command` on a call that may change state.
- **A decimal is a string**, exact, so that no precision is lost in a float. It is a
  plain `string` field that carries the contract's own `decimal` rule. A time is a `google.protobuf.Timestamp`.
- **`supports_` and `supported_`.** A bool that says whether a thing is supported starts `supports_`, and a
  list of what is accepted starts `supported_`, on a host and on a market alike.
- **A listing is paged** with `cursor` and `next_cursor`, and has no limit: the page size is the host's.
- A comment says what a thing is, its unit or sign, and when an optional value is absent. One sentence is the
  norm.

## The rules

Proto3 has no way to say that a field must be set: one left out arrives as an empty string, a zero or `false`,
and nothing fails. So the contract says it itself, as protovalidate rules, and whoever receives a message
can hold it to them with protovalidate's library for their language.

| Rule | On | Means |
|---|---|---|
| `required` | every field that is not `optional`, bar the cases below | set, and not empty or zero |
| `(buf.validate.oneof).required` | every `oneof` | one variant is set |
| `enum.defined_only`, and never zero | every enum | a value this version of the contract names |
| `string.decimal`, the contract's own | every price, size, amount, leverage and ratio | an exact decimal number |
| `string.positive`, the contract's own | the leverage of a `SetMarketLeverageRequest` | a decimal above zero |
| `string.pattern` | an asset ID, an expiry date, an option's strike | the written form the comment gives |
| `string.min_len = 1` | an `optional` or repeated string | absent, or something; never empty |
| `repeated.min_items = 1` | a list of IDs in a request, a list of what a market supports, a host's venues | not empty |
| `repeated.unique` | a host's venues | none named twice |

What the rules do not say, and why:

- **A `bool` or a number is not `required`**, because for those the rule means "not `false`" and "not zero",
  which are answers. A flag that must be stated is `optional` and `required` together: the field then tells
  absent from `false`, and absent is refused. An order to submit states everything this way and nothing in it
  has a default: `reduce_only`, a limit's `post_only`, and its time in force.
- **A trigger's `condition` is `optional`, and an order to submit states it.** `Trigger` is one message for an
  order submitted and an order read back. Read back, its condition is absent when the host does not report it;
  submitted, a rule on the order's type refuses a trigger without one.
- **A `message` string** may be empty.
- **Nothing about a number's value**: that a size is positive, or a price sits on its market's tick, is the
  host's to refuse, with an error code. The one exception is a leverage to set, which is above zero:
  `SetMarketLeverage` has no value that turns leverage off, so a zero is refused before it reaches a host.

The rules bind whoever sends. A gateway checks each request it receives. It does not check what a host
answers: a host's answers are held to the rules by its tests and by the conformance run, where every answer
and every stream message is converted to the contract and validated, and nothing is refused for it while
serving. A client checks its requests and does not check what it is answered, so an enum value or a variant
added after it was built reaches it as one it does not know, and is not refused.

A test in this module evaluates every rule in the contract, so one that cannot be compiled fails the build.
`buf lint` checks them too.
