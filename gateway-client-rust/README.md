# Plurex

The Rust client of the Plurex SDK.

Plurex is one trading API for many exchanges and brokers. You run the gateway on your own machine. Your program calls
the gateway over gRPC. This package has two parts. The first is the Rust code generated from the API. The second is a
thin layer over that code. The thin layer does two things:

- it sends your credential with each call on an account;
- it reads the error that a failed call carries.

It needs Rust 1.88 or later, and runs on [Tokio](https://tokio.rs).

The documentation is at [docs.plurex.io](https://docs.plurex.io). Start with the
[gateway quickstart](https://docs.plurex.io/quickstart/gateway). The
[API reference](https://docs.plurex.io/api-reference/overview) has every call and type.

## Install

```sh
cargo add plurex
cargo add tokio --features full
```

## A first call

Start a gateway first. The [Plurex SDK](https://github.com/Plurex/plurex-sdk#starting-a-gateway) explains how. Your
program connects to the gateway at `localhost:7070`.

A host is an exchange or a broker. It holds accounts and executes their orders. A venue is where a market trades. You
read market data from it. You do not need an API key to list the hosts of a gateway:

```rust,no_run
use plurex::GatewayClient;
use plurex::execution::hosts::v1::ListHostsRequest;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let gateway = GatewayClient::at("http://localhost:7070")?;
    for host in gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items {
        println!("{}", host.id);
    }
    Ok(())
}
```

The client connects when you make the first call. Make one client and keep it. Everything that you make from it uses
the same connection. To set up the connection yourself, for example to trust your own certificate, make a `Channel`
with `plurex::tonic` and give it to `GatewayClient::new`.

`GatewayClient` gives you the services of the API:

| You use | For |
|---|---|
| `gateway.hosts()` | the hosts, and the markets of each |
| `gateway.venues()` | the venues, their markets and their market data |
| `gateway.venue(id, Some(&credential))` | one venue: its markets and its market data. The credential is optional: give `None` for none |
| `gateway.account(&credential)` | reading and trading one account |
| `gateway.paper_account(&credential)` | adding and removing the funds of a paper account, and choosing its fees |
| `gateway.assets()` | the asset catalogue: which asset a host's name stands for, and what another host calls it |

The requests and responses are in `plurex::execution::hosts::v1`, `plurex::execution::venues::v1`, `plurex::paper::v1`
and `plurex::assets::v1`. The types that these share, such as `Instrument` and `ErrorDetail`, are in
`plurex::common::v1`.

- A field that holds another message, such as an order's `instrument`, is an `Option`. A field that can be left out is
  also an `Option`. An `Option` is `None` when the field is not set.
- A field that holds one of several variants is an `Option` of a Rust enum. Use `match` to see which variant the field
  holds.
- A field that holds one value from a fixed list, such as the side of an order, is an `i32`. To read it, call the
  method that has the name of the field, as in `order.side()`. To write it, use `into()`, as in
  `OrderSide::Buy.into()`.
- Prices, sizes and amounts are strings. Read them with a decimal library that can read an exponent, such as
  [bigdecimal](https://crates.io/crates/bigdecimal), because a small amount can be written as `1e-8`. An `f64` cannot
  hold every decimal exactly.
- A time is a `Timestamp`. `SystemTime::try_from` makes a `SystemTime` from it. `Timestamp::from` makes a `Timestamp`
  from a `SystemTime`.
- To read a call that streams, call `stream.message().await?` until it returns `None`. The stream closes when you drop
  it.

## The credential

A credential has three parts: an API key, its secret, and the ID of the provider that the key is for, such as `bybit`. A
call on an account carries the credential of that account. You keep the credential. The gateway does not store it.

```rust,no_run
use std::env;

use plurex::execution::hosts::v1::ListWalletsRequest;
use plurex::{ApiKeyCredential, GatewayClient};

async fn list_wallets(gateway: &GatewayClient) -> Result<(), Box<dyn std::error::Error>> {
    let credential = ApiKeyCredential::new("bybit", &env::var("BYBIT_API_KEY").unwrap_or_default(), &env::var("BYBIT_API_SECRET").unwrap_or_default())?;

    let mut account = gateway.account(&credential);
    for wallet in account.list_wallets(ListWalletsRequest::default()).await?.into_inner().items {
        println!("{} {}", wallet.asset, wallet.available);
    }
    Ok(())
}
```

- The provider of the credential chooses the host. The key chooses the account. Each host says in `provider_id` which
  provider's keys it takes.
- For a paper account, use the paper host's provider, such as `bybit-paper`, and the paper account's API key, which
  starts with `plxp_`.
- You cannot make a credential when its key or secret is empty. The error names the missing part.
- When you print a credential, the secret is left out.

## Reading an error

A call that fails returns a `Status`. `error_detail` reads the error that the gateway put in it. The error has a code
and a message. Your program acts on the code. A person reads the message.

```rust,no_run
use plurex::common::v1::{Instrument, instrument};
use plurex::execution::hosts::v1::GetMarketRequest;
use plurex::{GatewayClient, error_codes, error_detail};

async fn read_market(gateway: &GatewayClient) {
    let instrument = Instrument {
        base: "NOSUCHCOIN".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Spot(instrument::Spot {})),
    };
    let request = GetMarketRequest { host_id: "bybit".into(), instrument: Some(instrument) };
    if let Err(failed) = gateway.hosts().get_market(request).await {
        match error_detail(&failed) {
            Some(error) if error.code == error_codes::NOT_FOUND => println!("{}", error.message),
            _ => println!("the call failed: {failed}"),
        }
    }
}
```

- `error_detail` returns `None` when the failure carries no error. This happens, for example, when the gateway cannot be
  reached.
- `error_codes` lists the codes. A later version of the API can add a code. When your program meets a code that it does
  not know, it should act on the gRPC status of the failure, `failed.code()`.
- The gateway refuses a request that breaks a rule of the API. It uses the gRPC status `Code::InvalidArgument` and the
  code `VALIDATION_FAILED`. The error's `issues` list each field that is wrong, and what is wrong with it.
- When the code is `RATE_LIMITED`, `retry_after` says how long the host asks you to wait before you call it again. It is
  `None` when the host does not say.
- When a venue refuses a stream, `instruments` lists the instruments it was refused for.

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
