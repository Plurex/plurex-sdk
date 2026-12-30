//! The gateway quickstart: list a gateway's hosts and venues, read an order book with no key, then call an exchange
//! account and a paper account.
//!
//! Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as
//! BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The
//! paper account is on the paper host bybit-paper.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use plurex::common::v1::{Instrument, instrument};
use plurex::execution::hosts::v1::{ListHostsRequest, ListWalletsRequest};
use plurex::execution::venues::v1::{GetOrderBookL2Request, ListVenuesRequest};
use plurex::{ApiKeyCredential, GatewayClient, PaperApiKeyCredential};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    // region list
    for host in gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items {
        println!("host {} provider {} venues {:?}", host.id, host.provider_id, host.venue_ids);
    }

    for venue in gateway.venues().list_venues(ListVenuesRequest::default()).await?.into_inner().items {
        println!("venue {} takes a credential: {}", venue.id, venue.credential.is_some());
    }
    // endregion

    // region order-book
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };

    let request = GetOrderBookL2Request { venue_id: "bybit".into(), instrument: Some(btc_perp) };
    let book = gateway.venues().get_order_book_l2(request).await?.into_inner().order_book.unwrap_or_default();
    if let (Some(bid), Some(ask)) = (book.bids.first(), book.asks.first()) {
        println!("best bid {} best ask {}", bid.price, ask.price);
    }
    // endregion

    // region account
    let bybit = ApiKeyCredential::new(
        "bybit",
        &env::var("BYBIT_API_KEY").unwrap_or_default(),
        &env::var("BYBIT_API_SECRET").unwrap_or_default(),
    )?;
    let mut account = gateway.account(&bybit);

    for wallet in account.list_wallets(ListWalletsRequest::default()).await?.into_inner().items {
        println!("{} {} {}", wallet.asset, wallet.total, wallet.available);
    }
    // endregion

    // region paper
    let paper = PaperApiKeyCredential::new(
        "bybit-paper",
        &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
        &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
    )?;
    let mut account = gateway.account(&paper);
    let wallets = account.list_wallets(ListWalletsRequest::default()).await?.into_inner().items;
    // endregion

    assert!(!wallets.is_empty());
    Ok(())
}
