//! The client's parts, one after another: a first call, a credential on a call, the error of a call that fails, and an
//! order submitted to a paper account.
//!
//! Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as
//! BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The
//! paper account is on the paper host bybit-paper. It submits one order to the paper account, and cancels it if the
//! host accepts it.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use plurex::common::v1::{Instrument, OrderSide, instrument};
use plurex::execution::hosts::v1::{
    CancelOrderRequest, GetMarketRequest, LimitOrderTif, ListHostsRequest, ListWalletsRequest, NewOrder,
    SubmitOrderRequest, cancel_order_request, new_order,
};
use plurex::{ApiKeyCredential, GatewayClient, PaperApiKeyCredential, error_codes, error_detail};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    // region first-call
    for host in gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items {
        println!("{}", host.id);
    }
    // endregion

    // region credential
    let credential = ApiKeyCredential::new(
        "bybit",
        &env::var("BYBIT_API_KEY").unwrap_or_default(),
        &env::var("BYBIT_API_SECRET").unwrap_or_default(),
    )?;

    let mut account = gateway.account(&credential);
    for wallet in account.list_wallets(ListWalletsRequest::default()).await?.into_inner().items {
        println!("{} {}", wallet.asset, wallet.available);
    }
    // endregion

    let mut found = String::new();
    // region read-error
    let instrument = Instrument {
        base: "NOSUCHCOIN".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Spot(instrument::Spot {})),
    };
    let request = GetMarketRequest { host_id: "bybit".into(), instrument: Some(instrument) };
    if let Err(failed) = gateway.hosts().get_market(request).await {
        match error_detail(&failed) {
            Some(error) if error.code == error_codes::NOT_FOUND => {
                println!("{}", error.message);
                // endregion
                found = error.code;
                // region read-error
            }
            _ => return Err(failed.into()),
        }
    }
    // endregion
    assert_eq!(found, error_codes::NOT_FOUND);

    let mut placed = None;
    // region submit-order
    let paper = PaperApiKeyCredential::new(
        "bybit-paper",
        &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
        &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
    )?;
    let mut paper_account = gateway.account(&paper);

    let order = NewOrder {
        instrument: Some(Instrument {
            base: "BTC".into(),
            quote: "USDT".into(),
            r#type: Some(instrument::Type::Perp(instrument::Perp {})),
        }),
        side: OrderSide::Buy.into(),
        reduce_only: Some(false),
        r#type: Some(new_order::Type::Limit(new_order::Limit {
            size: "0.001".into(),
            price: "50000".into(),
            time_in_force: LimitOrderTif::Gtc.into(),
            post_only: Some(false),
        })),
        ..Default::default()
    };
    match paper_account.submit_order(SubmitOrderRequest { order: Some(order) }).await {
        Ok(response) => {
            let order = response.into_inner().order.ok_or("no order came back")?;
            println!("{} {:?}", order.id, order.state());
            // endregion
            placed = Some(order.id);
            // region submit-order
        }
        Err(refused) => {
            let error = error_detail(&refused).unwrap_or_default();
            match error.code.as_str() {
                error_codes::VALIDATION_FAILED => {
                    for issue in error.issues {
                        println!("{}: {}", issue.path(), issue.message);
                    }
                }
                error_codes::INSUFFICIENT_FUNDS => println!("the account cannot fund the order"),
                _ => println!("refused: {}", refused.message()),
            }
        }
    }
    // endregion

    if let Some(order_id) = placed {
        let command = cancel_order_request::Command::ById(cancel_order_request::ById { order_id });
        paper_account.cancel_order(CancelOrderRequest { command: Some(command) }).await?;
    }
    Ok(())
}
