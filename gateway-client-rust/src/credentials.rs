use std::error::Error;
use std::fmt;

use prost::Message;
use tonic::metadata::{Binary, MetadataValue};

use crate::common::v1::{Credential, credential};

/// A key and its secret, and the provider they belong to: an exchange, or a paper host. You call an account with it, on
/// the host that takes that provider's credentials; a venue that names that provider is called with it too. You keep it.
/// Printing it never shows its secret.
///
/// An exchange's key and a paper account's key have separate types, [`ApiKeyCredential`] and [`PaperApiKeyCredential`],
/// so that one is never mistaken for the other. No other type can be a credential.
pub trait AccountCredential: fmt::Debug + fmt::Display + Send + Sync + sealed::Sent {
    /// The provider the key is held with, such as `bybit` or `bybit-paper`.
    fn provider_id(&self) -> &str;

    /// The key, without its secret.
    fn key(&self) -> &str;
}

pub(crate) mod sealed {
    use tonic::metadata::{Binary, MetadataValue};

    pub trait Sent {
        /// The credential as it is sent in a call's metadata.
        fn sent(&self) -> MetadataValue<Binary>;
    }
}

/// An exchange's API key, as made at the exchange, for a host that trades real money.
#[derive(Clone)]
pub struct ApiKeyCredential(Parts);

/// A paper account's API key, as issued by Plurex, for a paper host. Its key starts with `plxp_`.
#[derive(Clone)]
pub struct PaperApiKeyCredential(Parts);

#[derive(Clone)]
struct Parts {
    provider_id: String,
    key: String,
    message: MetadataValue<Binary>,
}

/// A credential was made with a part missing. An environment variable that is set to nothing is one way to get it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MissingPart {
    provider_id: String,
    part: &'static str,
}

impl ApiKeyCredential {
    /// The credential of an exchange, whose provider is `provider_id`, such as `bybit`.
    pub fn new(provider_id: &str, key: &str, secret: &str) -> Result<Self, MissingPart> {
        Self::make(provider_id, key, secret, None)
    }

    /// The same, for an exchange that gives a key a passphrase as well as a secret.
    pub fn with_passphrase(provider_id: &str, key: &str, secret: &str, passphrase: &str) -> Result<Self, MissingPart> {
        Self::make(provider_id, key, secret, Some(present(provider_id, "passphrase", passphrase)?))
    }

    fn make(provider_id: &str, key: &str, secret: &str, passphrase: Option<String>) -> Result<Self, MissingPart> {
        let api_key = credential::ApiKey {
            key: present(provider_id, "key", key)?,
            secret: present(provider_id, "secret", secret)?,
            passphrase,
        };
        Parts::new(provider_id, key, credential::Credential::ApiKey(api_key)).map(Self)
    }
}

impl PaperApiKeyCredential {
    /// The credential of a paper account, on the paper host whose provider is `provider_id`, such as `bybit-paper`.
    pub fn new(provider_id: &str, key: &str, secret: &str) -> Result<Self, MissingPart> {
        let paper_api_key = credential::PaperApiKey {
            key: present(provider_id, "key", key)?,
            secret: present(provider_id, "secret", secret)?,
        };
        Parts::new(provider_id, key, credential::Credential::PaperApiKey(paper_api_key)).map(Self)
    }
}

impl Parts {
    fn new(provider_id: &str, key: &str, credential: credential::Credential) -> Result<Self, MissingPart> {
        let provider_id = present(provider_id, "provider", provider_id)?;
        let message = Credential { provider_id: provider_id.clone(), credential: Some(credential) };
        let mut message = MetadataValue::from_bytes(&message.encode_to_vec());
        message.set_sensitive(true);
        Ok(Self { provider_id, key: key.to_owned(), message })
    }

    fn write(&self, name: &str, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{name}(provider_id={}, key={})", self.provider_id, self.key)
    }
}

macro_rules! account_credential {
    ($name:ident) => {
        impl AccountCredential for $name {
            fn provider_id(&self) -> &str {
                &self.0.provider_id
            }

            fn key(&self) -> &str {
                &self.0.key
            }
        }

        impl sealed::Sent for $name {
            fn sent(&self) -> MetadataValue<Binary> {
                self.0.message.clone()
            }
        }

        /// The credential's type, provider and key. The secret is left out.
        impl fmt::Display for $name {
            fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                self.0.write(stringify!($name), f)
            }
        }

        /// The credential's type, provider and key. The secret is left out.
        impl fmt::Debug for $name {
            fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                self.0.write(stringify!($name), f)
            }
        }
    };
}

account_credential!(ApiKeyCredential);
account_credential!(PaperApiKeyCredential);

impl fmt::Display for MissingPart {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self.provider_id.as_str() {
            "" => write!(f, "the credential has no {}", self.part),
            provider_id => write!(f, "the credential of {provider_id} has no {}", self.part),
        }
    }
}

impl Error for MissingPart {}

fn present(provider_id: &str, part: &'static str, value: &str) -> Result<String, MissingPart> {
    if value.is_empty() {
        return Err(MissingPart { provider_id: provider_id.to_owned(), part });
    }
    Ok(value.to_owned())
}
