//! Connect to a gateway that serves TLS, trusting the certificate chain it was given.
//!
//! Start a gateway that serves TLS at gateway.internal.example:7070, and put its certificate chain in tls/chain.pem.
//! This example needs no API key, because listing hosts needs none.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! To call a gateway that serves in plaintext instead, set PLUREX_GATEWAY to its address.

// region setup
use std::env;
use std::error::Error;
use std::fs;

use plurex::GatewayClient;
use plurex::execution::hosts::v1::ListHostsRequest;
use plurex::tonic::transport::{Certificate, Channel, ClientTlsConfig};

// endregion
fn over_tls() -> Result<GatewayClient, Box<dyn Error>> {
    // region setup
    let chain = Certificate::from_pem(fs::read("tls/chain.pem")?);
    let channel = Channel::from_static("https://gateway.internal.example:7070")
        .tls_config(ClientTlsConfig::new().ca_certificate(chain))?
        .connect_lazy();
    let gateway = GatewayClient::new(channel);
    // endregion
    Ok(gateway)
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    // PLUREX_GATEWAY is set where the examples are checked, to call a gateway instead.
    let gateway = match env::var("PLUREX_GATEWAY") {
        Ok(plaintext) => GatewayClient::at(format!("http://{plaintext}"))?,
        Err(_) => over_tls()?,
    };
    assert!(!gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items.is_empty());
    Ok(())
}
