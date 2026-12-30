//! From paper to live: the address, the host ID and the credential are all that a program changes.
//!
//! Start a gateway that has Bybit's plugin and the paper plugin first. Put a Bybit API key in the environment, as
//! BYBIT_API_KEY and BYBIT_API_SECRET, and a paper account's API key, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The
//! paper account is on the paper host bybit-paper. It reads both accounts and places no order.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use plurex::common::v1::{Instrument, instrument};
use plurex::execution::hosts::v1::{GetMarketRequest, ListWalletsRequest, Wallet};
use plurex::{AccountCredential, ApiKeyCredential, GatewayClient, PaperApiKeyCredential};

// endregion
/// Reads a market of the host and the account's wallets, as a program does on either host.
async fn read(
    gateway: &GatewayClient,
    host_id: &str,
    credential: &impl AccountCredential,
) -> Result<Vec<Wallet>, Box<dyn Error>> {
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };
    let request = GetMarketRequest { host_id: host_id.into(), instrument: Some(btc_perp) };
    gateway.hosts().get_market(request).await?;
    Ok(gateway.account(credential).list_wallets(ListWalletsRequest::default()).await?.into_inner().items)
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let through_gateway = GatewayClient::at(format!("http://{address}"))?;

    {
        // region swap
        // Paper
        let gateway = GatewayClient::at("https://app.plurex.io")?;
        let host_id = "bybit-paper";
        let credential = PaperApiKeyCredential::new(
            "bybit-paper",
            &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
            &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
        )?;
        // endregion

        // A client connects at its first call, so nothing is sent to Plurex Cloud. The paper account is read through
        // the gateway, which is the other address the page gives for it.
        drop(gateway);
        assert!(!read(&through_gateway, host_id, &credential).await?.is_empty());
    }

    {
        // region swap

        // Live
        let gateway = GatewayClient::at(format!("http://{address}"))?;
        let host_id = "bybit";
        let credential = ApiKeyCredential::new(
            "bybit",
            &env::var("BYBIT_API_KEY").unwrap_or_default(),
            &env::var("BYBIT_API_SECRET").unwrap_or_default(),
        )?;
        // endregion

        assert!(!read(&gateway, host_id, &credential).await?.is_empty());
    }
    Ok(())
}
