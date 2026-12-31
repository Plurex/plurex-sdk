# gateway-api

The contract of the gRPC API, as `.proto` files under `src/main/proto`. They are the source of truth: you can generate a
client in any language from them, and the Kotlin code for the messages and services in this repository is generated from
them.

The contract has five packages. Four hold the services, and each of them builds on the fifth, `plurex.common.v1`.

## `plurex.common.v1`

What every other package uses. It has no service.

| File | Holds |
|---|---|
| `common.proto` | how a market is named and described: `Instrument`, `InstrumentType` and `ContractDetails`; an amount of an asset, `AssetValue`; the side of an order; and how a paged query describes itself |
| `credentials.proto` | the `Credential` that a call carries |
| `errors.proto` | the `ErrorDetail` that a failed call carries, and the list of error codes |
| `rules.proto` | the contract's own validation rules, `decimal` and `positive` |

No package with a service imports another, with one exception: `plurex.paper.v1` is about an account on a host, and
uses the `Wallet` of `plurex.execution.hosts.v1`.

## `plurex.execution.hosts.v1`

Trading on execution hosts. A host is the exchange or broker that holds an account, or a paper host that simulates
one. The gateway serves it to your programs. It mirrors the public REST API of Plurex Cloud, operation for
operation and model for model, so what you learn on one holds on the other.

| Service | Is | Credential |
|---|---|---|
| `HostService` | the hosts a gateway trades on, and each one's markets and order rules | none |
| `AccountService` | reading and trading one account on its host | that account's credential |

Where it differs from the REST API, and why:

- **Each call carries the credential of the account it is for, and you keep that credential.** You do not connect
  accounts to Plurex, and nothing stores your credential: you send it with every call. A `Credential` is a key and the
  provider it is for. Put it, serialized, in the call's metadata under `plurex-credential-bin`, never in the request
  message.
- **A credential names its provider.** A provider is the company or service that your key is for, such as `bybit`; the
  API knows it only by its ID. `Host.provider_id` names the provider whose credentials work on that host, and a provider
  has at most one host. So no request carries a host ID or an account ID: the credential's provider picks the host, and
  its key picks the account.
- **A paper key is a separate kind of key.** A paper host has its own ID (`bybit-paper` beside `bybit`), is its own
  provider, and takes a `PaperApiKey` where an exchange's host takes an `ApiKey`. Both hold a key and a secret; an
  exchange's key also has a passphrase where the exchange uses one, and a paper key starts with `plxp_`. So your program
  moves from paper to live by changing its credential, and an exchange's key is not sent to a paper host by mistake: the
  gateway refuses a credential of a kind its host does not take, before it sends anything anywhere.
- **No account administration.** You cannot connect, create, rename or delete accounts here. Funding a paper account is
  in a separate contract, below. `Host.supported_credential_types` says which kinds of credential a host accepts.
- **A stream is a gRPC server stream.** It has no `Ended` message: when a stream stops, it ends with a gRPC status. It
  needs no keepalive message either.
- **An error is a gRPC status** with an `ErrorDetail` in its details. That holds a `code`, a `message` for people to
  read, the host's own error code and text where the host gave them, and a list of `issues` when the error can name each
  fault. A code is a string, one of those listed in `errors.proto` with the gRPC status that comes with each.
- **No envelopes.** Every call has its own request and response message, which can gain fields.

Where a host's market trades, and whether it is open:

- **A host's market names the venue it trades on**, in `Market.venue_id`, and a host lists the venues its markets trade
  on, in `Host.venue_ids`. The market's data is read from that venue's market for the same instrument: its order book is
  the one your order joins. An exchange's host names the exchange's own venue; a paper host names the venue of the
  exchange it models; a broker's host can name several, some of them another provider's.
- **The venue is always stated, never inferred** from a host and a venue sharing a name. The gateway lists a venue only
  if that venue's plugin is loaded, but the ID says where the market trades either way.
- **A market's venue does not tell you your account's mark price or funding.** The venue reports a mark price and a
  funding rate, but only the host can say what it applies to your account.
- **A host's market has a status**: whether the host takes orders on the market. It is open, closing only, closed, or
  the host's own description of some other state, which is never treated as open. A market is listed whatever its
  status. Whether the market is trading on its venue is a different status, on the venue's market, with its own set of
  values.

## `plurex.execution.venues.v1`

Market data from execution venues, the places where markets trade and prices form. This contract is still a draft. The
gateway serves it for the venues its provider plugins add: the Binance, Bybit and VALR plugins each add their own
exchange's venue.

| Service | Is | Credential |
|---|---|---|
| `VenueService` | the venues a gateway reads, each venue's markets, and what each venue reports about them | the venue's credential, if it takes one |

- **A venue is not a host.** What a venue has is the same for everyone: what is trading, and at what price. Accounts and
  orders belong to a host. One exchange is often both, but they are still two separate things. A host's market names the
  venue it trades on, and the instrument is the same on both.
- **The gateway keeps nothing.** Each read is one request to the venue, with the answer converted to the contract's
  messages. Each stream is one connection to the venue, converted the same way, opened when you open the stream and
  closed when it closes.
- **You name a stream's markets when you open it**, and they do not change: for other markets, open another stream. So
  there is nothing to send once a stream is open.
- **On every venue, every stream sends a reset, then updates.** A reset is a market's whole state and comes first for
  each market; then an update comes for each change. A reset can come again at any time and replaces what you held. A
  book update holds the levels that changed, each with its new total size; a size of zero removes the level. Every other
  value is sent whole in every message. There is no other message, and no keepalive.
- **A stream that ends does not reconnect.** It ends with a gRPC status, as an account stream does. To continue, open
  another; it starts with a reset.
- **There is no ticker.** Each kind of price, the best bid and ask, the statistics, the indicative funding and the open
  interest is a separate value, read and streamed on its own, with its own time.
- **A value the venue does not report is absent**, never zero and never estimated.
- **A venue and each of its markets say what they offer**: which reads and which streams, whether each comes from the
  venue directly or is built by the gateway from something the venue has, and on what terms. A call that a market does
  not offer is refused before anything is sent.
- **A venue's market has a status**: whether the venue says it is trading. A perpetual also has its funding terms, so
  that you can compare its rate with another venue's. Whether a host takes orders on the market is the status of that
  host's market.
- **A venue says whether it takes a credential**, from which provider, and whether one is required. It is the
  `Credential` naming that provider, sent the same way as on an account call: a venue and a host that name the same
  provider take the same key.

## `plurex.paper.v1`

What a paper account has that an exchange's account does not. It is a separate contract, so that
`plurex.execution.hosts.v1` holds only what every host does, which is what the conformance suite tests a host against.

| Service | Is | Credential |
|---|---|---|
| `PaperAccountService` | putting simulated funds into a paper account and taking them out, and the fees it is charged | that account's `PaperApiKey` |

- **You call it the same way as `AccountService`**: with the account's credential in the call's metadata, and no host ID
  or account ID in any request. It uses the `Instrument`, `AssetValue` and error codes of `plurex.common.v1`, and the
  `Wallet` of `plurex.execution.hosts.v1`.
- **It is served where paper hosts are**: by Plurex Cloud, and by a gateway for the paper hosts it offers.
  A call with an exchange's `ApiKey` is refused with `INVALID_CREDENTIAL`.
- **A deposit or a withdrawal returns the wallet as it is afterwards**, and appears in the account's transactions as
  `DEPOSIT` or `WITHDRAWAL`.
- **Fees come in tiers**: a host offers a list of tiers, each with default rates and with rates for the markets a
  pattern matches, and an account is on one tier. A rate is a percentage of the value traded.
- **You cannot create or delete a paper account here.** A key is issued for an account that already exists.

## `plurex.assets.v1`

The asset catalogue. Each host has its own names for assets, so two hosts can name one asset differently. The
catalogue gives each asset one identifier and keeps the names each exchange uses for it.
[`assets/README.md`](../assets/README.md) says what the catalogue is.

| Service | Is | Credential |
|---|---|---|
| `AssetService` | which asset a host's name stands for, the name a host uses for an asset in markets of one instrument type, and the catalogue's assets | none |

- **A gateway serves it when it has the asset catalogue's plugin.** That plugin is not a provider plugin: it adds
  this service and no host. The gateway's image with the tag `-all` holds it.
- **A call takes a host's ID**, and the catalogue answers whether or not the gateway lists that host. For a paper host,
  the catalogue returns the names of its model host.
- **A name with no asset is an answer, not an error.** The response then has no asset in it.

## How the contract is written

- The contract is checked with `buf lint`, using the standard rules, and formatted with `buf format`. A change that
  would break a client of what `main` publishes fails the build. Adding a field, an enum value, a `oneof` member or a
  call does not break a client; removing or renaming any of them does.
- **`optional` means the value can be absent**, and the field's comment says when. A field without `optional` is always
  set. This holds for message fields too, even though proto3 does not need the word for them.
- **Constraints are written as rules**, in [protovalidate](https://protovalidate.com)'s annotations, beside the field
  they apply to. See [The rules](#the-rules).
- **An enum's zero value is never sent.** A client treats it as a value it does not know, as it does any value added
  after the client was built.
- **A type with variants is one message with a `oneof`.** Each variant is a nested message, empty if it carries nothing,
  so that it can gain fields. Fields that every variant shares sit beside the `oneof`. If a `oneof` is not set, it holds
  a variant the client does not know, and the client skips it.
- **A request with variants** holds them in a `oneof` named `query`, or named `command` if the call may change state.
- **A decimal is an exact string**, so that no precision is lost to a float. It is a plain `string` field with the
  contract's own `decimal` rule. A time is a `google.protobuf.Timestamp`.
- **`supports_` and `supported_`.** A bool that says whether something is supported has a name starting `supports_`, and
  a list of what is accepted has a name starting `supported_`, on hosts and markets alike.
- **A listing is paged** with `cursor` and `next_cursor`. You cannot set a limit: the host chooses the page size.
- A comment says what a thing is, its unit or sign, and when an optional value is absent. Most comments are one
  sentence.

## The rules

Proto3 has no way to say that a field must be set: a field left out arrives as an empty string, a zero or `false`, and
nothing fails. So the contract states it itself, as protovalidate rules, and whoever receives a message can check it
against them with protovalidate's library for their language.

| Rule | On | Means |
|---|---|---|
| `required` | every field that is not `optional`, except the cases below | set, and not empty or zero |
| `(buf.validate.oneof).required` | every `oneof` | one variant is set |
| `enum.defined_only`, and never zero | every enum | a value this version of the contract names |
| `string.decimal`, the contract's own | every price, size, amount, leverage and ratio | an exact decimal number |
| `string.positive`, the contract's own | the leverage of a `SetMarketLeverageRequest` | a decimal above zero |
| `string.asset_name`, the contract's own | an instrument's base and quote | 1 to 32 letters, digits and full stops, with letters in capitals where their script has them |
| `string.pattern` | an identifier of the asset catalogue, an expiry date, an option's strike | in the format the field's comment gives |
| `string.min_len = 1` | an `optional` or repeated string | absent, or not empty |
| `repeated.min_items = 1` | a list of IDs in a request, a list of what a market supports, a host's venues | not empty |
| `repeated.unique` | a host's venues | none named twice |

What the rules do not say, and why:

- **A `bool` or a number is not `required`**, because for them the rule would mean "not `false`" or "not zero", and
  those are valid answers. A flag that must be stated is both `optional` and `required`: the field can then tell absent
  from `false`, and absent is refused. An order to submit states everything this way, and nothing in it has a default:
  `reduce_only`, a limit order's `post_only`, and its time in force.
- **A trigger's `condition` is `optional`, but an order you submit must state it.** `Trigger` is one message, used both
  for an order you submit and for an order you read back. On an order read back, the condition is absent when the host
  does not report it; on an order you submit, a rule on the order's type refuses a trigger without one.
- **Nothing about a number's value**: if a size is not positive, or a price is not on its market's tick, it is the host
  that refuses it, with an error code. The one exception is the leverage you set, which must be above zero:
  `SetMarketLeverage` has no value that turns leverage off, so a zero is refused before it reaches a host.

The rules bind whoever sends a message. The gateway checks each request it receives. It does not check the answers a
host gives: those are held to the rules by the host's tests and by the conformance run, where every answer and every
stream message is converted to the contract and validated. While serving, the gateway does not refuse a host's answer
for breaking a rule. The clients check neither the requests they send nor the answers they get, so an enum value or a
variant added after a client was built reaches it as one it does not know, and is not refused.

A test in this module evaluates every rule in the contract, so a rule that cannot be compiled fails the build.
`buf lint` checks the rules too.
