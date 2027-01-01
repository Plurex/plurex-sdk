# Plurex

The Rust client of the [Plurex SDK](https://github.com/Plurex/plurex-sdk): one trading API for many exchanges.

It needs Rust 1.88 or later, and runs on [Tokio](https://tokio.rs).

## Install

```sh
cargo add plurex
cargo add tokio --features full
```

## A first call

First [start a gateway](https://github.com/Plurex/plurex-sdk#quick-start) on your own machine. Then list the
exchanges you can trade on. This needs no API key:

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

## Use an account

Give the gateway client your API key, its secret and the ID of the exchange:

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

The client sends the key with each call, and the gateway does not store it.

For a [paper account](https://docs.plurex.io/quickstart/paper), use the ID of a paper exchange, such as `bybit-paper`,
and the paper account's key.

## Learn more

- [Examples](https://github.com/Plurex/plurex-sdk/tree/main/gateway-client-rust/examples)
- [Using a client](https://docs.plurex.io/gateway/clients): the services, credentials and errors
- [Guides](https://docs.plurex.io/guides/orders) to orders, accounts and market data
- [API reference](https://docs.plurex.io/api-reference/overview)

## Licence

Apache License 2.0. Copyright 2026 Plurex Technologies Ltd.
