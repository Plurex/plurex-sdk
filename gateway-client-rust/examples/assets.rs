//! Find which asset a host's name stands for, and the name another host uses for that asset.
//!
//! A host gives every asset under its own name. Start a gateway that has the asset catalogue's plugin first: the image
//! `-all` holds it. This example needs no API key.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use plurex::GatewayClient;
use plurex::assets::v1::{FindAssetRequest, FindNameRequest};
use plurex::common::v1::InstrumentType;

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    // region find-asset
    // Bybit calls Raydium RAYDIUM. The catalogue's identifier for it is RAY.
    let request = FindAssetRequest { host_id: "bybit".into(), name: "RAYDIUM".into() };
    let asset = gateway.assets().find_asset(request).await?.into_inner().asset.unwrap_or_default();
    println!("{}", asset.id);
    // endregion
    assert_eq!(asset.id, "RAY");

    // region find-name
    // The name another host uses for the same asset, in a perpetual.
    let request =
        FindNameRequest { host_id: "bybit-paper".into(), asset_id: asset.id, r#type: InstrumentType::Perp.into() };
    let name = gateway.assets().find_name(request).await?.into_inner().name;
    if let Some(name) = &name {
        println!("{name}");
    }
    // endregion
    assert_eq!(name.as_deref(), Some("RAYDIUM"));

    // region no-asset
    // 1000PEPE is a unit that a perpetual is quoted in, so the catalogue has no asset for it.
    let request = FindAssetRequest { host_id: "bybit".into(), name: "1000PEPE".into() };
    let unit = gateway.assets().find_asset(request).await?.into_inner().asset;
    if unit.is_none() {
        println!("1000PEPE has no asset");
    }
    // endregion
    assert_eq!(unit, None);
    Ok(())
}
