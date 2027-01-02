//! The client against a gateway that is faked here: a gRPC server in this process, on loopback.

use std::collections::{BTreeMap, BTreeSet};
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use prost::Message;
use tokio::net::TcpListener;
use tokio_stream::wrappers::TcpListenerStream;
use tokio_stream::{Stream, StreamExt};
use tonic::metadata::MetadataMap;
use tonic::transport::Server;
use tonic::{Code, Request, Response, Status};

use crate::assets::v1::asset_service_server::{AssetService, AssetServiceServer};
use crate::assets::v1::*;
use crate::common::v1::{AssetValue, Credential, ErrorDetail, Instrument, credential, instrument};
use crate::errors::StatusDetails;
use crate::execution::hosts::v1 as hosts;
use crate::execution::hosts::v1::account_service_server::{AccountService, AccountServiceServer};
use crate::execution::hosts::v1::host_service_server::{HostService, HostServiceServer};
use crate::execution::venues::v1 as venues;
use crate::execution::venues::v1::venue_service_server::{VenueService, VenueServiceServer};
use crate::paper::v1::paper_account_service_server::{PaperAccountService, PaperAccountServiceServer};
use crate::paper::v1::*;
use crate::*;

const USDT: &str = "USDT";

/// What the fake gateway was asked: each call's metadata, by method.
#[derive(Clone, Default)]
struct Asked(Arc<Mutex<BTreeMap<&'static str, MetadataMap>>>);

impl Asked {
    fn note<T>(&self, method: &'static str, request: &Request<T>) {
        self.0.lock().unwrap().insert(method, request.metadata().clone());
    }

    fn metadata(&self, method: &str) -> MetadataMap {
        self.0.lock().unwrap().get(method).unwrap_or_else(|| panic!("{method} was not called")).clone()
    }

    /// The credential a call arrived with, where it carried one.
    fn credential(&self, method: &str) -> Option<Credential> {
        let metadata = self.metadata(method);
        let mut sent = metadata.get_all_bin(CREDENTIAL_METADATA_KEY).iter();
        let credential = sent.next()?;
        assert!(sent.next().is_none(), "{method} carried more than one credential");
        Some(Credential::decode(credential.to_bytes().unwrap()).unwrap())
    }
}

#[tonic::async_trait]
impl HostService for Asked {
    async fn list_hosts(
        &self,
        request: Request<hosts::ListHostsRequest>,
    ) -> Result<Response<hosts::ListHostsResponse>, Status> {
        self.note("list_hosts", &request);
        let items = vec![hosts::Host { id: "bybit".into(), ..Default::default() }];
        Ok(Response::new(hosts::ListHostsResponse { items, ..Default::default() }))
    }

    /// Refuses as a gateway does: with the error in the details of the status.
    async fn list_markets(
        &self,
        request: Request<hosts::ListMarketsRequest>,
    ) -> Result<Response<hosts::ListMarketsResponse>, Status> {
        let message = format!("No host {}", request.into_inner().host_id);
        let detail = ErrorDetail {
            code: "NOT_FOUND".into(),
            message: message.clone(),
            retry_after: Some(prost_types::Duration { seconds: 9, nanos: 0 }),
            instruments: vec![btc_perp()],
            ..Default::default()
        };
        let details = StatusDetails {
            code: Code::NotFound as i32,
            message: message.clone(),
            details: vec![prost_types::Any {
                type_url: "type.googleapis.com/plurex.common.v1.ErrorDetail".into(),
                value: detail.encode_to_vec(),
            }],
        };
        Err(Status::with_details(Code::NotFound, message, details.encode_to_vec().into()))
    }

    /// Fails with no error in its status, as a proxy or the network makes one.
    async fn get_market(
        &self,
        _: Request<hosts::GetMarketRequest>,
    ) -> Result<Response<hosts::GetMarketResponse>, Status> {
        Err(Status::unavailable("connection lost"))
    }
}

#[tonic::async_trait]
impl AccountService for Asked {
    async fn list_wallets(
        &self,
        request: Request<hosts::ListWalletsRequest>,
    ) -> Result<Response<hosts::ListWalletsResponse>, Status> {
        self.note("list_wallets", &request);
        let items = vec![hosts::Wallet { id: "wallet-usdt".into(), asset: USDT.into(), ..Default::default() }];
        Ok(Response::new(hosts::ListWalletsResponse { items, ..Default::default() }))
    }
}

type Prices = Pin<Box<dyn Stream<Item = Result<venues::SubscribeToPricesResponse, Status>> + Send>>;

#[tonic::async_trait]
impl VenueService for Asked {
    async fn list_venues(
        &self,
        request: Request<venues::ListVenuesRequest>,
    ) -> Result<Response<venues::ListVenuesResponse>, Status> {
        self.note("list_venues", &request);
        Ok(Response::new(Default::default()))
    }

    async fn list_funding_periods(
        &self,
        _: Request<venues::ListFundingPeriodsRequest>,
    ) -> Result<Response<venues::ListFundingPeriodsResponse>, Status> {
        let period = venues::FundingPeriod {
            rate: "0.0001".into(),
            settlement_price: Some("50010".into()),
            settlement_price_kind: Some(venues::PriceKind::Mark as i32),
            ..Default::default()
        };
        Ok(Response::new(venues::ListFundingPeriodsResponse { items: vec![period], ..Default::default() }))
    }

    async fn subscribe_to_prices(
        &self,
        request: Request<venues::SubscribeToPricesRequest>,
    ) -> Result<Response<Prices>, Status> {
        self.note("subscribe_to_prices", &request);
        assert_eq!(request.get_ref().venue_id, "bybit");
        let prices = request.into_inner().instruments.into_iter().map(|instrument| {
            Ok(venues::SubscribeToPricesResponse { instrument: Some(instrument), ..Default::default() })
        });
        Ok(Response::new(Box::pin(tokio_stream::iter(prices.collect::<Vec<_>>()))))
    }
}

#[tonic::async_trait]
impl AssetService for Asked {
    async fn find_asset(&self, request: Request<FindAssetRequest>) -> Result<Response<FindAssetResponse>, Status> {
        self.note("find_asset", &request);
        Ok(Response::new(Default::default()))
    }
}

#[tonic::async_trait]
impl PaperAccountService for Asked {
    async fn deposit(&self, request: Request<DepositRequest>) -> Result<Response<DepositResponse>, Status> {
        self.note("deposit", &request);
        let AssetValue { asset, value } = request.into_inner().amount.unwrap();
        let wallet = hosts::Wallet { id: "wallet-usdt".into(), asset, total: value, ..Default::default() };
        Ok(Response::new(DepositResponse { wallet: Some(wallet) }))
    }
}

async fn start() -> (GatewayClient, Asked) {
    let asked = Asked::default();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let server = Server::builder()
        .add_service(HostServiceServer::new(asked.clone()))
        .add_service(AccountServiceServer::new(asked.clone()))
        .add_service(VenueServiceServer::new(asked.clone()))
        .add_service(AssetServiceServer::new(asked.clone()))
        .add_service(PaperAccountServiceServer::new(asked.clone()));
    tokio::spawn(server.serve_with_incoming(TcpListenerStream::new(listener)));
    (GatewayClient::at(format!("http://{address}")).unwrap(), asked)
}

fn btc_perp() -> Instrument {
    Instrument { base: "BTC".into(), quote: "USDT".into(), r#type: Some(instrument::Type::Perp(instrument::Perp {})) }
}

fn live() -> ApiKeyCredential {
    ApiKeyCredential::new("bybit", "live-public", "live-secret").unwrap()
}

fn paper() -> ApiKeyCredential {
    ApiKeyCredential::new("bybit-paper", "plxp_abc", "paper-secret").unwrap()
}

fn wallets() -> hosts::ListWalletsRequest {
    hosts::ListWalletsRequest::default()
}

#[tokio::test]
async fn an_account_call_carries_its_credential_in_the_metadata() {
    let (gateway, asked) = start().await;

    let read = gateway.account(&paper()).list_wallets(wallets()).await.unwrap().into_inner();

    assert_eq!(read.items[0].id, "wallet-usdt");
    assert_eq!(read.items[0].asset, USDT);
    let api_key = credential::ApiKey { key: "plxp_abc".into(), secret: "paper-secret".into(), passphrase: None };
    assert_eq!(
        asked.credential("list_wallets"),
        Some(Credential {
            provider_id: "bybit-paper".into(),
            credential: Some(credential::Credential::ApiKey(api_key)),
        })
    );
}

#[tokio::test]
async fn each_account_is_called_with_its_own_credential() {
    let (gateway, asked) = start().await;
    let (mut on_paper, mut on_live) = (gateway.account(&paper()), gateway.account(&live()));

    on_live.list_wallets(wallets()).await.unwrap();
    assert_eq!(asked.credential("list_wallets").unwrap().provider_id, "bybit");
    on_paper.list_wallets(wallets()).await.unwrap();
    assert_eq!(asked.credential("list_wallets").unwrap().provider_id, "bybit-paper");

    // A program that chooses between them holds either as one type.
    let chosen: Box<dyn AccountCredential> = Box::new(live());
    gateway.account(&*chosen).list_wallets(wallets()).await.unwrap();
    assert_eq!(asked.credential("list_wallets").unwrap().provider_id, chosen.provider_id());
}

#[tokio::test]
async fn a_keys_passphrase_is_sent_where_it_has_one_and_only_there() {
    let (gateway, asked) = start().await;
    let passphrase = || {
        let credential::Credential::ApiKey(sent) = asked.credential("list_wallets").unwrap().credential.unwrap();
        sent.passphrase
    };

    let with_passphrase = ApiKeyCredential::with_passphrase("okx", "key", "secret", "sesame").unwrap();
    gateway.account(&with_passphrase).list_wallets(wallets()).await.unwrap();
    assert_eq!(passphrase().as_deref(), Some("sesame"));

    gateway.account(&live()).list_wallets(wallets()).await.unwrap();
    assert_eq!(passphrase(), None);
}

#[tokio::test]
async fn a_call_that_is_not_an_accounts_carries_no_credential() {
    let (gateway, asked) = start().await;

    gateway.account(&live()).list_wallets(wallets()).await.unwrap();
    gateway.hosts().list_hosts(hosts::ListHostsRequest::default()).await.unwrap();
    gateway.assets().find_asset(FindAssetRequest::default()).await.unwrap();
    gateway.venues().list_venues(venues::ListVenuesRequest::default()).await.unwrap();

    for method in ["list_hosts", "find_asset", "list_venues"] {
        assert_eq!(asked.credential(method), None, "{method}");
    }
}

#[tokio::test]
async fn a_venue_is_called_without_a_credential() {
    let (gateway, asked) = start().await;

    let request = venues::SubscribeToPricesRequest::default();
    gateway.venue("bybit", None).subscribe_to_prices(request).await.unwrap();

    assert_eq!(asked.credential("subscribe_to_prices"), None);
}

#[tokio::test]
async fn a_venues_client_refuses_a_request_that_names_another_venue() {
    let (gateway, _) = start().await;

    let request = venues::SubscribeToPricesRequest { venue_id: "valr".into(), ..Default::default() };
    let refused = gateway.venue("bybit", None).subscribe_to_prices(request).await.unwrap_err();

    assert_eq!(refused.code(), Code::InvalidArgument);
    assert_eq!(refused.message(), "The request names the venue valr, not bybit");
}

#[tokio::test]
async fn a_venues_client_keeps_to_the_message_size_you_set() {
    let (gateway, _) = start().await;
    let venue = || gateway.venue("bybit", None);
    let request = || venues::SubscribeToPricesRequest { instruments: vec![btc_perp()], ..Default::default() };

    let mut within = venue().subscribe_to_prices(request()).await.unwrap().into_inner();
    assert!(within.message().await.is_ok());
    let mut beyond = venue().max_decoding_message_size(1).subscribe_to_prices(request()).await.unwrap().into_inner();
    assert_eq!(beyond.message().await.unwrap_err().code(), Code::OutOfRange);
}

#[tokio::test]
async fn a_stream_carries_its_credential_and_a_coin_named_in_another_script() {
    let (gateway, asked) = start().await;
    let instrument = Instrument {
        base: "币安人生".into(),
        quote: USDT.into(),
        r#type: Some(instrument::Type::Spot(instrument::Spot {})),
    };
    let request = venues::SubscribeToPricesRequest {
        instruments: vec![instrument.clone()],
        kind: venues::PriceKind::Mark.into(),
        ..Default::default()
    };

    let stream = gateway.venue("bybit", Some(&live())).subscribe_to_prices(request).await.unwrap().into_inner();
    let read: Vec<_> = stream.map(|price| price.unwrap().instrument.unwrap()).collect().await;

    assert_eq!(read, [instrument]);
    assert_eq!(asked.credential("subscribe_to_prices").unwrap().provider_id, "bybit");
}

#[tokio::test]
async fn metadata_and_a_deadline_given_to_a_call_go_with_the_credential() {
    let (gateway, asked) = start().await;
    let mut request = Request::new(wallets());
    request.metadata_mut().insert("x-trace", "abc".parse().unwrap());
    request.set_timeout(Duration::from_secs(5));

    gateway.account(&live()).list_wallets(request).await.unwrap();

    assert_eq!(asked.metadata("list_wallets").get("x-trace").unwrap(), "abc");
    assert!(asked.metadata("list_wallets").contains_key("grpc-timeout"));
    assert_eq!(asked.credential("list_wallets").unwrap().provider_id, "bybit");
}

#[tokio::test]
async fn a_paper_account_is_funded_with_its_key() {
    let (gateway, asked) = start().await;
    let amount = AssetValue { asset: USDT.into(), value: "1000".into() };

    let request = DepositRequest { amount: Some(amount) };
    let funded = gateway.paper_account(&paper()).deposit(request).await.unwrap().into_inner();

    assert_eq!(funded.wallet.unwrap().total, "1000");
    assert_eq!(asked.credential("deposit").unwrap().provider_id, "bybit-paper");
}

#[tokio::test]
async fn the_error_of_a_failed_call_is_read_from_its_status() {
    let (gateway, _) = start().await;

    let request = hosts::ListMarketsRequest { host_id: "nowhere".into(), ..Default::default() };
    let failed = gateway.hosts().list_markets(request).await.unwrap_err();

    assert_eq!(failed.code(), Code::NotFound);
    let detail = error_detail(&failed).unwrap();
    assert_eq!((detail.code.as_str(), detail.message.as_str()), (error_codes::NOT_FOUND, "No host nowhere"));
    assert_eq!(detail.retry_after, Some(prost_types::Duration { seconds: 9, nanos: 0 }));
    assert_eq!(detail.instruments, vec![btc_perp()]);
}

#[tokio::test]
async fn a_funding_period_says_which_kind_of_price_it_was_settled_at() {
    let (gateway, _) = start().await;

    let request = venues::ListFundingPeriodsRequest { venue_id: "bybit".into(), ..Default::default() };
    let listed = gateway.venues().list_funding_periods(request).await.unwrap().into_inner();

    assert_eq!(listed.items[0].settlement_price(), "50010");
    assert_eq!(listed.items[0].settlement_price_kind(), venues::PriceKind::Mark);
}

#[tokio::test]
async fn a_failure_whose_status_carries_no_error_has_none() {
    let (gateway, _) = start().await;

    let failed = gateway.hosts().get_market(hosts::GetMarketRequest::default()).await.unwrap_err();

    assert_eq!(failed.code(), Code::Unavailable);
    assert_eq!(error_detail(&failed), None);
    assert_eq!(error_detail(&Status::with_details(Code::Internal, "", vec![255, 255].into())), None);
}

#[tokio::test]
async fn a_credential_never_shows_its_secret() {
    let (gateway, _) = start().await;
    let with_passphrase = ApiKeyCredential::with_passphrase("okx", "key", "live-secret", "sesame").unwrap();
    for credential in [&live() as &dyn AccountCredential, &paper(), &with_passphrase] {
        let account = gateway.account(credential);
        let shown = format!("{credential} {credential:?} {credential:#?} {account:?}");
        assert!(shown.contains(credential.key()));
        assert!(!shown.contains("secret") && !shown.contains("sesame"), "{shown}");
        assert!(credential.sent().is_sensitive());
    }
}

#[test]
fn a_credential_with_a_part_missing_is_refused_and_the_part_is_named() {
    for (refused, message) in [
        (ApiKeyCredential::new("", "key", "secret").unwrap_err(), "the credential has no provider"),
        (ApiKeyCredential::new("bybit", "", "secret").unwrap_err(), "the credential of bybit has no key"),
        (ApiKeyCredential::new("bybit-paper", "a", "").unwrap_err(), "the credential of bybit-paper has no secret"),
        (
            ApiKeyCredential::with_passphrase("okx", "key", "secret", "").unwrap_err(),
            "the credential of okx has no passphrase",
        ),
    ] {
        assert_eq!(refused.to_string(), message);
    }
}

/// Nothing answers there: the call fails because it cannot connect, and not because the client has no TLS.
#[cfg(feature = "tls")]
#[tokio::test]
async fn an_https_address_is_called_over_tls() {
    let gateway = GatewayClient::at("https://127.0.0.1:1").unwrap();

    let failed = gateway.hosts().list_hosts(hosts::ListHostsRequest::default()).await.unwrap_err();

    let shown = format!("{failed:?}");
    assert!(shown.contains("ConnectionRefused") && !shown.contains("HttpsUriWithoutTlsSupport"), "{shown}");
}

/// The contract is in the repository, and not in the package.
#[test]
fn the_codes_are_the_ones_the_contract_lists() {
    let Ok(contract) = std::fs::read_to_string("../gateway-api/src/main/proto/plurex/common/v1/errors.proto") else {
        return;
    };
    let is_code = |word: &&str| word.chars().all(|c| c.is_ascii_uppercase() || c == '_');
    let head = contract.split("message ErrorDetail").next().unwrap();
    let listed: BTreeSet<&str> = head
        .lines()
        .filter_map(|line| line.strip_prefix("//   ")?.split(' ').next())
        .filter(|word| !word.is_empty())
        .filter(is_code)
        .collect();

    let ours: BTreeSet<&str> = include_str!("errors.rs")
        .lines()
        .filter_map(|line| {
            let (name, value) = line.trim().strip_prefix("pub const ")?.split_once(": &str = ")?;
            assert_eq!(value, format!("\"{name}\";"));
            Some(name)
        })
        .collect();

    assert!(!listed.is_empty());
    assert_eq!(ours, listed);
}
