//! The Rust client of the Plurex SDK.
//!
//! Plurex is one trading API for many exchanges and brokers. A [`GatewayClient`] calls a gateway, or Plurex Cloud. An
//! account is called with a credential: an [`ApiKeyCredential`] or a [`PaperApiKeyCredential`]. [`error_detail`] reads
//! the error that a failed call carries.
//!
//! The requests and responses are in [`execution::hosts::v1`], [`execution::venues::v1`], [`paper::v1`] and
//! [`assets::v1`]. What they share is in [`common::v1`].
//!
//! ```no_run
//! use plurex::GatewayClient;
//! use plurex::execution::hosts::v1::ListHostsRequest;
//!
//! # async fn list() -> Result<(), Box<dyn std::error::Error>> {
//! let gateway = GatewayClient::at("http://localhost:7070")?;
//! for host in gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items {
//!     println!("{}", host.id);
//! }
//! # Ok(())
//! # }
//! ```

#[cfg(doctest)]
#[doc = include_str!("../README.md")]
struct Readme;

mod client;
mod credentials;
mod errors;
#[cfg(test)]
mod tests;
mod venue;

pub use client::{AccountClient, CREDENTIAL_METADATA_KEY, Carrying, GatewayClient, PaperAccountClient};
pub use credentials::{AccountCredential, ApiKeyCredential, MissingPart, PaperApiKeyCredential};
pub use errors::{error_codes, error_detail};
pub use prost_types;
pub use tonic;
pub use venue::VenueClient;

/// The asset catalogue.
pub mod assets {
    #[allow(clippy::all)]
    pub mod v1 {
        include!("gen/plurex.assets.v1.rs");
    }
}

/// What the other packages share.
pub mod common {
    #[allow(clippy::all)]
    pub mod v1 {
        include!("gen/plurex.common.v1.rs");
    }
}

/// Trading, and the market data it is done on.
pub mod execution {
    /// Hosts and their markets, and the accounts they hold.
    pub mod hosts {
        #[allow(clippy::all)]
        pub mod v1 {
            include!("gen/plurex.execution.hosts.v1.rs");
        }
    }

    /// Venues, their markets and their market data.
    pub mod venues {
        #[allow(clippy::all)]
        pub mod v1 {
            include!("gen/plurex.execution.venues.v1.rs");
        }
    }
}

/// What only a paper account has.
pub mod paper {
    #[allow(clippy::all)]
    pub mod v1 {
        include!("gen/plurex.paper.v1.rs");
    }
}
