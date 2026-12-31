use tonic::codec::{CompressionEncoding, Streaming};
use tonic::service::interceptor::InterceptedService;
use tonic::transport::Channel;
use tonic::{IntoRequest, Response, Status};

use crate::client::Carrying;
use crate::execution::venues::v1::venue_service_client::VenueServiceClient;
use crate::execution::venues::v1::*;

/// One venue: its markets and its market data. [`GatewayClient::venue`](crate::GatewayClient::venue) makes it.
///
/// It has the calls of [`VenueServiceClient`] that name a venue, and puts this venue's ID in each request, so you leave
/// `venue_id` out. A request that names another venue fails with [`Code::InvalidArgument`](tonic::Code::InvalidArgument)
/// and is not sent.
#[derive(Clone, Debug)]
pub struct VenueClient {
    id: String,
    calls: VenueServiceClient<InterceptedService<Channel, Carrying>>,
}

macro_rules! calls {
    ($($call:ident($request:ty) -> $response:ty;)*) => {
        impl VenueClient {
            $(
                #[doc = concat!("[`", stringify!($call), "`](VenueServiceClient::", stringify!($call), ") of this venue.")]
                pub async fn $call(
                    &mut self,
                    request: impl IntoRequest<$request>,
                ) -> Result<Response<$response>, Status> {
                    let mut request = request.into_request();
                    self.name(&mut request.get_mut().venue_id)?;
                    self.calls.$call(request).await
                }
            )*
        }
    };
}

calls! {
    list_markets(ListMarketsRequest) -> ListMarketsResponse;
    get_market(GetMarketRequest) -> GetMarketResponse;
    get_order_book_l2(GetOrderBookL2Request) -> GetOrderBookL2Response;
    get_order_book_l1(GetOrderBookL1Request) -> GetOrderBookL1Response;
    get_recent_trades(GetRecentTradesRequest) -> GetRecentTradesResponse;
    get_price(GetPriceRequest) -> GetPriceResponse;
    get_market_statistics(GetMarketStatisticsRequest) -> GetMarketStatisticsResponse;
    get_indicative_funding(GetIndicativeFundingRequest) -> GetIndicativeFundingResponse;
    get_open_interest(GetOpenInterestRequest) -> GetOpenInterestResponse;
    list_candles(ListCandlesRequest) -> ListCandlesResponse;
    list_funding_periods(ListFundingPeriodsRequest) -> ListFundingPeriodsResponse;
    subscribe_to_order_book_l2s(SubscribeToOrderBookL2sRequest) -> Streaming<SubscribeToOrderBookL2sResponse>;
    subscribe_to_order_book_l1s(SubscribeToOrderBookL1sRequest) -> Streaming<SubscribeToOrderBookL1sResponse>;
    subscribe_to_trades(SubscribeToTradesRequest) -> Streaming<SubscribeToTradesResponse>;
    subscribe_to_prices(SubscribeToPricesRequest) -> Streaming<SubscribeToPricesResponse>;
    subscribe_to_market_statistics(SubscribeToMarketStatisticsRequest) -> Streaming<SubscribeToMarketStatisticsResponse>;
    subscribe_to_indicative_fundings(SubscribeToIndicativeFundingsRequest) -> Streaming<SubscribeToIndicativeFundingsResponse>;
    subscribe_to_open_interests(SubscribeToOpenInterestsRequest) -> Streaming<SubscribeToOpenInterestsResponse>;
    subscribe_to_candles(SubscribeToCandlesRequest) -> Streaming<SubscribeToCandlesResponse>;
}

impl VenueClient {
    pub(crate) fn new(id: String, calls: VenueServiceClient<InterceptedService<Channel, Carrying>>) -> Self {
        Self { id, calls }
    }

    /// Compresses requests with `encoding`. The gateway must support it, or it fails the call.
    #[must_use]
    pub fn send_compressed(self, encoding: CompressionEncoding) -> Self {
        Self { calls: self.calls.send_compressed(encoding), ..self }
    }

    /// Accepts responses compressed with `encoding`.
    #[must_use]
    pub fn accept_compressed(self, encoding: CompressionEncoding) -> Self {
        Self { calls: self.calls.accept_compressed(encoding), ..self }
    }

    /// The largest message, in bytes, that this client reads. It is 4 MB unless you set it.
    #[must_use]
    pub fn max_decoding_message_size(self, limit: usize) -> Self {
        Self { calls: self.calls.max_decoding_message_size(limit), ..self }
    }

    /// The largest message, in bytes, that this client sends. It has no limit unless you set it.
    #[must_use]
    pub fn max_encoding_message_size(self, limit: usize) -> Self {
        Self { calls: self.calls.max_encoding_message_size(limit), ..self }
    }

    fn name(&self, venue_id: &mut String) -> Result<(), Status> {
        if !venue_id.is_empty() && *venue_id != self.id {
            let message = format!("The request names the venue {venue_id}, not {}", self.id);
            return Err(Status::invalid_argument(message));
        }
        venue_id.clone_from(&self.id);
        Ok(())
    }
}
