use prost::Message;
use tonic::Status;

use crate::common::v1::ErrorDetail;

/// The codes an [`ErrorDetail`] carries, as listed in the contract's `errors.proto`. A code not listed here was added
/// after this client was built: handle it by the gRPC status it came with.
pub mod error_codes {
    pub const INVALID_REQUEST: &str = "INVALID_REQUEST";
    pub const VALIDATION_FAILED: &str = "VALIDATION_FAILED";
    pub const INVALID_CREDENTIAL: &str = "INVALID_CREDENTIAL";
    pub const NOT_SUPPORTED: &str = "NOT_SUPPORTED";
    pub const CREDENTIAL_REJECTED: &str = "CREDENTIAL_REJECTED";
    pub const ACCESS_DENIED: &str = "ACCESS_DENIED";
    pub const ACCOUNT_SUSPENDED: &str = "ACCOUNT_SUSPENDED";
    pub const NOT_FOUND: &str = "NOT_FOUND";
    pub const ORDER_NOT_FOUND: &str = "ORDER_NOT_FOUND";
    pub const DUPLICATE_CLIENT_ORDER_ID: &str = "DUPLICATE_CLIENT_ORDER_ID";
    pub const ORDER_ALREADY_CLOSED: &str = "ORDER_ALREADY_CLOSED";
    pub const INSUFFICIENT_FUNDS: &str = "INSUFFICIENT_FUNDS";
    pub const REJECTED: &str = "REJECTED";
    pub const CANCEL_ALL_FAILED: &str = "CANCEL_ALL_FAILED";
    pub const RATE_LIMITED: &str = "RATE_LIMITED";
    pub const SLOW_CONSUMER: &str = "SLOW_CONSUMER";
    pub const UNAVAILABLE: &str = "UNAVAILABLE";
    pub const VENUE_CLOSED_STREAM: &str = "VENUE_CLOSED_STREAM";
    pub const UPSTREAM_TIMEOUT: &str = "UPSTREAM_TIMEOUT";
    pub const UPSTREAM_FAILURE: &str = "UPSTREAM_FAILURE";
    pub const UNEXPECTED_ERROR: &str = "UNEXPECTED_ERROR";
}

/// The error a refusal carries, read from the status of a failed call. There is none when the failure carries none, as
/// with a network error.
pub fn error_detail(status: &Status) -> Option<ErrorDetail> {
    let sent = StatusDetails::decode(status.details()).ok()?;
    let detail = sent.details.iter().find(|detail| detail.type_url.ends_with("/plurex.common.v1.ErrorDetail"))?;
    ErrorDetail::decode(detail.value.as_slice()).ok()
}

/// `google.rpc.Status`, which gRPC sends the details of a status in.
#[derive(Clone, PartialEq, Message)]
pub(crate) struct StatusDetails {
    #[prost(int32, tag = "1")]
    pub code: i32,
    #[prost(string, tag = "2")]
    pub message: String,
    #[prost(message, repeated, tag = "3")]
    pub details: Vec<prost_types::Any>,
}
