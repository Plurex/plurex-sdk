//! Read what a host, its market and the market's venue declare, and branch on it.
//!
//! Start a gateway that has a host's plugin and its venue's first. This example needs no API key, because reading
//! capabilities needs none.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use plurex::GatewayClient;
use plurex::common::v1::{Instrument, instrument};
use plurex::execution::hosts::v1::{
    GetOrderRequest, Host, ListHostsRequest, get_order_request, untraded_closed_orders_listed,
};
use plurex::execution::venues::v1::DataSource;
use plurex::execution::{hosts, venues};

// endregion
// region find-by-client-order-id
/// The request this host takes for a client order ID, or None where it takes none.
fn find_by_client_order_id(host: &Host, instrument: Instrument, client_order_id: String) -> Option<GetOrderRequest> {
    let can = host.capabilities.as_ref()?.get_order?;
    let query = if can.supports_by_client_order_id {
        get_order_request::Query::ByClientOrderId(get_order_request::ByClientOrderId { client_order_id })
    } else if can.supports_by_client_order_id_for_instrument {
        get_order_request::Query::ByClientOrderIdForInstrument(get_order_request::ByClientOrderIdForInstrument {
            instrument: Some(instrument),
            client_order_id,
        })
    } else {
        return None;
    };
    Some(GetOrderRequest { query: Some(query) })
}
// endregion

// region setup
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    let host = gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items.swap_remove(0);
    let can = host.capabilities.clone().unwrap_or_default();
    // region branch
    if host.id == "bybit" {
        // never: this breaks on the next exchange
    }
    if can.get_order.is_some_and(|get_order| get_order.supports_by_client_order_id) {
        // read, then branch
    }
    // endregion

    // region market-and-venue
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };
    let host = gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items.swap_remove(0);
    let can = host.capabilities.clone().unwrap_or_default();

    let request = hosts::v1::GetMarketRequest { host_id: host.id.clone(), instrument: Some(btc_perp.clone()) };
    let market = gateway.hosts().get_market(request).await?.into_inner().market.unwrap_or_default();

    let types = market.order_types.unwrap_or_default();
    let post_only = types.limit.and_then(|limit| limit.options).is_some_and(|options| options.supports_post_only);
    let has_market_orders = types.market.is_some();
    let leverage = market.setting_specs.and_then(|settings| settings.leverage);
    let can_set_leverage =
        can.supports_set_market_leverage && leverage.is_some_and(|spec| spec.set_effect_scope.is_some());
    let untraded = market.untraded_closed_orders_listed.and_then(|spec| spec.listed);
    let always_lists_untraded = matches!(untraded, Some(untraded_closed_orders_listed::Listed::Always(_)));

    let request = venues::v1::GetMarketRequest { venue_id: market.venue_id, instrument: Some(btc_perp.clone()) };
    let venue_market = gateway.venues().get_market(request).await?.into_inner().market.unwrap_or_default();

    let data = venue_market.data.unwrap_or_default();
    let top_of_book = data.order_book_l1.and_then(|spec| spec.subscribe_source); // None where it has no stream
    let made_by_the_gateway = top_of_book == Some(DataSource::Emulated.into());
    let mark = data.prices.and_then(|prices| prices.mark);
    let has_mark_price = mark.is_some_and(|spec| spec.get_source.is_some());
    // endregion

    // What the gateway's first host, its BTC perpetual and that market's venue declare.
    let found = find_by_client_order_id(&host, btc_perp, "grid-buy-0041".into()).and_then(|request| request.query);
    assert!(matches!(found, Some(get_order_request::Query::ByClientOrderId(_))));
    assert!(post_only && has_market_orders && can_set_leverage && always_lists_untraded);
    assert!(top_of_book.is_some() && !made_by_the_gateway && has_mark_price);
    Ok(())
}
