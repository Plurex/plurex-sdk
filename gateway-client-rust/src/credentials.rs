use std::error::Error;
use std::fmt;

use prost::Message;
use tonic::metadata::{Binary, MetadataValue};

use crate::common::v1::{Credential, credential};

/// A key and its secret, and the provider they belong to: an exchange, or a paper host. Use it to call your account
/// with that provider, and that provider's venue if the venue takes a key. Neither the client nor a gateway stores it.
/// Printing it never shows its secret.
///
/// [`ApiKeyCredential`] is the one kind. A type of your own cannot be a credential.
pub trait AccountCredential: fmt::Debug + fmt::Display + Send + Sync + sealed::Sent {
    /// The provider that the key is for, such as `bybit` or `bybit-paper`.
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

/// An API key: an exchange's, or a paper account's.
#[derive(Clone)]
pub struct ApiKeyCredential {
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
    /// The credential of an account with the provider `provider_id`, such as `bybit` or `bybit-paper`.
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
        let provider_id = present(provider_id, "provider", provider_id)?;
        let credential = Some(credential::Credential::ApiKey(api_key));
        let message = Credential { provider_id: provider_id.clone(), credential };
        let mut message = MetadataValue::from_bytes(&message.encode_to_vec());
        message.set_sensitive(true);
        Ok(Self { provider_id, key: key.to_owned(), message })
    }
}

impl AccountCredential for ApiKeyCredential {
    fn provider_id(&self) -> &str {
        &self.provider_id
    }

    fn key(&self) -> &str {
        &self.key
    }
}

impl sealed::Sent for ApiKeyCredential {
    fn sent(&self) -> MetadataValue<Binary> {
        self.message.clone()
    }
}

/// The credential's type, provider and key. The secret is left out.
impl fmt::Display for ApiKeyCredential {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "ApiKeyCredential(provider_id={}, key={})", self.provider_id, self.key)
    }
}

/// The credential's type, provider and key. The secret is left out.
impl fmt::Debug for ApiKeyCredential {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Display::fmt(self, f)
    }
}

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
