//! Read the error of a call that fails: its gRPC status, its code and its issues.
//!
//! Start a gateway first. This example needs no API key. The request it makes breaks a rule of the contract, so the
//! gateway refuses it.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use plurex::common::v1::{Instrument, instrument};
use plurex::execution::hosts::v1::GetMarketRequest;
use plurex::{GatewayClient, error_codes, error_detail};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    let mut read = None;
    // region read-error
    let lowercase = Instrument {
        base: "btc".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Spot(instrument::Spot {})),
    };
    let request = GetMarketRequest { host_id: "bybit".into(), instrument: Some(lowercase) };
    if let Err(failed) = gateway.hosts().get_market(request).await {
        // No ErrorDetail: the connection failed, or your own deadline passed.
        let Some(detail) = error_detail(&failed) else { return Err(failed.into()) };
        println!("{:?} {}", failed.code(), detail.code);
        for issue in &detail.issues {
            println!("{} - {}", issue.path(), issue.message);
        }
        // endregion
        read = Some(detail);
        // region read-error
    }
    // endregion

    let read = read.ok_or("the call did not fail")?;
    assert_eq!(read.code, error_codes::VALIDATION_FAILED);
    assert!(read.issues.iter().map(|issue| issue.path()).eq(["instrument.base"]));
    Ok(())
}
