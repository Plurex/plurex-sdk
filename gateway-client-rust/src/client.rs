use std::fmt;

use tonic::metadata::{Binary, MetadataValue};
use tonic::service::Interceptor;
use tonic::service::interceptor::InterceptedService;
use tonic::transport::{self, Channel, Endpoint};
use tonic::{Request, Status};

use crate::assets::v1::asset_service_client::AssetServiceClient;
use crate::credentials::{AccountCredential, PaperApiKeyCredential};
use crate::execution::hosts::v1::account_service_client::AccountServiceClient;
use crate::execution::hosts::v1::host_service_client::HostServiceClient;
use crate::execution::venues::v1::venue_service_client::VenueServiceClient;
use crate::paper::v1::paper_account_service_client::PaperAccountServiceClient;
use crate::venue::VenueClient;

/// The metadata entry a credential is sent in, as a serialized `plurex.common.v1.Credential`.
pub const CREDENTIAL_METADATA_KEY: &str = "plurex-credential-bin";

/// The calls on one account, each with the account's credential.
pub type AccountClient = AccountServiceClient<InterceptedService<Channel, Carrying>>;

/// The calls only a paper account has, each with the account's credential.
pub type PaperAccountClient = PaperAccountServiceClient<InterceptedService<Channel, Carrying>>;

/// A client of one gateway, or of Plurex Cloud. Plurex Cloud serves the same contract for its paper hosts.
///
/// Reading the hosts and their markets needs no credential. You read a venue's market data through
/// [`venues`](Self::venues), or one venue's through [`venue`](Self::venue), which takes a credential if the venue has a
/// use for one. You read and trade an account through [`account`](Self::account), with its credential, which you keep: neither this client nor a
/// gateway stores one. You fund a paper account, and choose its fees, through [`paper_account`](Self::paper_account).
/// You find which asset a host's name stands for, and what another host calls that asset, through
/// [`assets`](Self::assets).
///
/// Each of these makes a new client of the one service. It is cheap, and all of them share the channel's connection.
///
/// A request is sent as you give it. The gateway checks it against the rules written in the contract: one that breaks a
/// rule fails with [`Code::InvalidArgument`](tonic::Code::InvalidArgument).
#[derive(Clone, Debug)]
pub struct GatewayClient {
    channel: Channel,
}

impl GatewayClient {
    /// A client of what serves the API at `address`, such as `http://localhost:7070` or `https://app.plurex.io`. It
    /// connects at the first call, and again when the connection is lost. An address that starts with `https` is
    /// trusted by the certificate authorities that browsers trust.
    ///
    /// It is called inside a Tokio runtime. For anything else, such as a certificate authority of your own or a timeout
    /// on every call, make the channel and give it to [`new`](Self::new).
    pub fn at(address: impl Into<String>) -> Result<Self, transport::Error> {
        let endpoint = Endpoint::from_shared(address.into())?;
        #[cfg(feature = "tls")]
        let endpoint = match endpoint.uri().scheme_str() {
            Some("https") => endpoint.tls_config(transport::ClientTlsConfig::new().with_enabled_roots())?,
            _ => endpoint,
        };
        Ok(Self::new(endpoint.connect_lazy()))
    }

    /// A client over a channel that you make. Clients made over clones of one channel share its connection.
    pub fn new(channel: Channel) -> Self {
        Self { channel }
    }

    /// The hosts the gateway trades on, and their markets.
    pub fn hosts(&self) -> HostServiceClient<Channel> {
        HostServiceClient::new(self.channel.clone())
    }

    /// The venues the gateway reads, their markets, and what each venue reports about them, for the venues that take no
    /// credential or do not require one.
    pub fn venues(&self) -> VenueServiceClient<Channel> {
        VenueServiceClient::new(self.channel.clone())
    }

    /// The asset catalogue: which asset a host's name stands for, and the name another host uses for the same asset.
    /// Each host has its own names for assets, so use this when your program works with more than one host. It needs no
    /// credential. A gateway serves it when it has the asset catalogue's plugin, which the image `-all` holds; where it
    /// is not served, each call fails with [`Code::Unimplemented`](tonic::Code::Unimplemented).
    pub fn assets(&self) -> AssetServiceClient<Channel> {
        AssetServiceClient::new(self.channel.clone())
    }

    /// One venue: its markets and its market data. The venue's ID is put in every request, so you leave `venue_id` out.
    ///
    /// The credential is optional: give `None` for none. If you give one, every call carries it. A venue says whether it
    /// takes one, whether it requires one, and which provider's key it is. A venue that takes none ignores it.
    pub fn venue(&self, venue_id: impl Into<String>, credential: Option<&dyn AccountCredential>) -> VenueClient {
        let carrying = Carrying(credential.map(|credential| credential.sent()));
        VenueClient::new(venue_id.into(), VenueServiceClient::with_interceptor(self.channel.clone(), carrying))
    }

    /// The account that `credential` is the key to, on the host of the provider it names. Every call on what this
    /// returns carries the credential in its metadata, never in a message.
    pub fn account(&self, credential: &(impl AccountCredential + ?Sized)) -> AccountClient {
        AccountServiceClient::with_interceptor(self.channel.clone(), Carrying(Some(credential.sent())))
    }

    /// The calls only a paper account has, for the account that `credential` is the key to: adding and removing its
    /// simulated funds, and choosing the fees it is charged. The type of `credential` stops an exchange's key from being
    /// sent here.
    pub fn paper_account(&self, credential: &PaperApiKeyCredential) -> PaperAccountClient {
        use crate::credentials::sealed::Sent;
        PaperAccountServiceClient::with_interceptor(self.channel.clone(), Carrying(Some(credential.sent())))
    }
}

/// Puts a credential beside the caller's own metadata on every call. A [`GatewayClient`] makes it.
#[derive(Clone)]
pub struct Carrying(Option<MetadataValue<Binary>>);

impl Interceptor for Carrying {
    fn call(&mut self, mut request: Request<()>) -> Result<Request<()>, Status> {
        if let Some(credential) = &self.0 {
            request.metadata_mut().insert_bin(CREDENTIAL_METADATA_KEY, credential.clone());
        }
        Ok(request)
    }
}

impl fmt::Debug for Carrying {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Carrying(a credential)")
    }
}
