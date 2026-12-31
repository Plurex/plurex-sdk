//! Find the venue a host's market trades on, and read both statuses.
//!
//! Start a gateway that has a host's plugin and its venue's first. This example needs no API key, because reading
//! hosts, venues and their markets needs none.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use plurex::GatewayClient;
use plurex::common::v1::{Instrument, instrument};
use plurex::execution::{hosts, venues};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    // region venue-of-market
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };

    // The host's market: how it is traded, and the venue it trades on.
    let request = hosts::v1::GetMarketRequest { host_id: "bybit".into(), instrument: Some(btc_perp.clone()) };
    let host_market = gateway.hosts().get_market(request).await?.into_inner().market.unwrap_or_default();

    // The same instrument on that venue, which is where you read its market data.
    let request = venues::v1::GetMarketRequest { venue_id: host_market.venue_id.clone(), instrument: Some(btc_perp) };
    let venue_market = gateway.venues().get_market(request).await?.into_inner().market.unwrap_or_default();
    // endregion
    assert_eq!(venue_market.instrument, host_market.instrument);

    // region statuses
    let host_status = host_market.status.and_then(|status| status.status);
    let takes_orders = matches!(host_status, Some(hosts::v1::market_status::Status::Open(_)));
    let venue_status = venue_market.status.and_then(|status| status.status);
    let is_trading = matches!(venue_status, Some(venues::v1::market_status::Status::Trading(_)));
    // endregion
    assert!(takes_orders && is_trading);
    Ok(())
}
