//! Build a credential for an exchange account and for a paper account, call an account with one, and choose what each
//! venue is called with.
//!
//! Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as
//! BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. It
//! reads the exchange account and places no order.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::collections::HashMap;
use std::env;
use std::error::Error;

use plurex::execution::hosts::v1::ListWalletsRequest;
use plurex::execution::venues::v1::{ListMarketsRequest, ListVenuesRequest};
use plurex::{AccountCredential, ApiKeyCredential, GatewayClient, PaperApiKeyCredential};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let live = ApiKeyCredential::new(
        "bybit",
        &env::var("BYBIT_API_KEY").unwrap_or_default(),
        &env::var("BYBIT_API_SECRET").unwrap_or_default(),
    )?;
    let paper = PaperApiKeyCredential::new(
        "bybit-paper",
        &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
        &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
    )?;

    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;

    // Every call on this account carries the credential.
    let mut account = gateway.account(&live);
    let wallets = account.list_wallets(ListWalletsRequest::default()).await?.into_inner().items;
    // endregion
    assert!(!wallets.is_empty());
    let on_paper = gateway.account(&paper).list_wallets(ListWalletsRequest::default()).await?.into_inner().items;
    assert!(!on_paper.is_empty());

    // region venues
    let keys: HashMap<&str, &dyn AccountCredential> = HashMap::from([("bybit", &live as _)]); // your credentials, by provider

    // For each venue you can read, what you make its reads and streams on.
    let mut readable = HashMap::new();
    for venue in gateway.venues().list_venues(ListVenuesRequest::default()).await?.into_inner().items {
        let takes = venue.credential.unwrap_or_default();
        let key = keys.get(takes.provider_id.as_str()).copied();
        if key.is_some() || !takes.required {
            readable.insert(venue.id.clone(), gateway.venue(venue.id, key));
        }
        // else: a venue you hold no key for
    }
    // endregion
    let bybit = readable.get_mut("bybit").expect("the gateway serves bybit");
    assert!(!bybit.list_markets(ListMarketsRequest::default()).await?.into_inner().items.is_empty());

    // A venue that takes no credential ignores one that is sent.
    let mut with_key = gateway.venue("bybit", Some(&live));
    assert!(!with_key.list_markets(ListMarketsRequest::default()).await?.into_inner().items.is_empty());
    Ok(())
}
