//! First calls to a gateway: list its hosts and venues, and read the error of a call that fails.
//!
//! Start a gateway first. This example needs no API key, because listing hosts and venues needs none.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

use std::env;
use std::error::Error;

use plurex::common::v1::{Instrument, instrument};
use plurex::execution::hosts::v1::{GetMarketRequest, ListHostsRequest};
use plurex::execution::venues::v1::ListVenuesRequest;
use plurex::{GatewayClient, error_codes, error_detail};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());

    // The gateway runs on your own machine and does not use TLS there, so the address starts with http.
    let gateway = GatewayClient::at(format!("http://{address}"))?;

    // A host is an exchange or a broker that holds accounts and executes their orders.
    // A list comes in pages. A page that is not the last has a cursor. Ask again with that cursor for the next page,
    // until a page has none.
    let mut page = gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner();
    let mut hosts = page.items;
    while page.next_cursor.is_some() {
        page = gateway.hosts().list_hosts(ListHostsRequest { cursor: page.next_cursor }).await?.into_inner();
        hosts.append(&mut page.items);
    }

    println!("Hosts:");
    for host in hosts {
        // A provider is the company or service an API key is held with.
        // provider_id names the provider whose API keys work on this host.
        println!("  {} (takes the API keys of {})", host.id, host.provider_id);
    }

    // A venue is where a market trades and its price forms. You read market data from it.
    println!("Venues:");
    for venue in gateway.venues().list_venues(ListVenuesRequest::default()).await?.into_inner().items {
        println!("  {}", venue.id);
    }

    // A call that fails returns a Status. The gateway puts an error in it, with a code your program can act on and a
    // message for a person to read.
    let instrument = Instrument {
        base: "NOSUCHCOIN".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Spot(instrument::Spot {})),
    };
    let request = GetMarketRequest { host_id: "bybit".into(), instrument: Some(instrument) };
    if let Err(failed) = gateway.hosts().get_market(request).await {
        // No error came with the failure, for example because the gateway is not running.
        let Some(error) = error_detail(&failed) else { return Err(failed.into()) };
        println!("Reading NOSUCHCOIN-USDT on bybit failed: {}: {}", error.code, error.message);
        if error.code == error_codes::NOT_FOUND {
            println!("The host has no such market.");
        }
    }
    Ok(())
}
