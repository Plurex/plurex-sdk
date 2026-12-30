//! Build instruments, find a host's markets by instrument, and read what a size means.
//!
//! Start a gateway first. This example needs no API key, because reading a host's markets needs none.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use plurex::GatewayClient;
use plurex::common::v1::{ContractType, Instrument, InstrumentType, instrument};
use plurex::execution::hosts::v1::{GetMarketRequest, ListMarketsRequest};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    // region build
    let btc = |quote: &str, r#type: instrument::Type| Instrument {
        base: "BTC".into(),
        quote: quote.into(),
        r#type: Some(r#type),
    };
    let expiry = "2027-03-26".to_string();

    let spot = btc("USDT", instrument::Type::Spot(instrument::Spot {}));
    let perp = btc("USDT", instrument::Type::Perp(instrument::Perp {}));
    let inverse_perp = btc("USD", instrument::Type::PerpInv(instrument::PerpInv {}));
    let future = btc("USDT", instrument::Type::Future(instrument::Future { expiry: expiry.clone() }));
    let inverse_future = btc("USD", instrument::Type::FutureInv(instrument::FutureInv { expiry }));
    // endregion

    // region type
    let is_perp = matches!(perp.r#type, Some(instrument::Type::Perp(_)));
    // endregion
    assert!(is_perp);
    assert!([&spot, &inverse_perp, &future, &inverse_future].iter().all(|other| other.r#type != perp.r#type));

    // region find
    let request = ListMarketsRequest {
        host_id: "bybit".into(),
        quote: Some("USDT".into()),
        types: vec![InstrumentType::Perp.into()],
        ..Default::default()
    };
    let markets = gateway.hosts().list_markets(request).await?.into_inner().items;
    for market in &markets {
        println!("{} {:?}", market.symbol, market.instrument);
    }
    // endregion
    assert!(markets.iter().map(|market| market.instrument.as_ref()).eq([Some(&perp)]));

    // region contract-details
    let request = GetMarketRequest { host_id: "bybit".into(), instrument: Some(inverse_perp) };
    let market = gateway.hosts().get_market(request).await?.into_inner().market.unwrap_or_default();
    let details = market.contract_details.unwrap_or_default();
    println!(
        "{:?} {} {} settles in {}",
        details.contract_type(),
        details.contract_size,
        details.contract_size_asset,
        details.settlement_asset()
    );
    // endregion
    assert_eq!(details.contract_type(), ContractType::Inverse);
    Ok(())
}
