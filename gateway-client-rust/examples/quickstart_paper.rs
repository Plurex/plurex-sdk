//! The paper quickstart: submit a paper order, read it back and cancel it.
//!
//! Put a paper account's API key in the environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the
//! paper host bybit-paper and has funds.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!     cargo add bigdecimal
//!
//! It calls Plurex Cloud at app.plurex.io, and needs no gateway. To call a gateway that has the paper plugin instead,
//! set PLUREX_GATEWAY to its address.

// region setup
use std::env;
use std::error::Error;

use bigdecimal::{BigDecimal, RoundingMode};
use plurex::common::v1::{Instrument, OrderSide, instrument};
use plurex::execution::hosts::v1::{
    CancelOrderRequest, GetMarketRequest, GetOrderRequest, LimitOrderTif, ListHostsRequest, NewOrder, OrderState,
    SubmitOrderRequest, cancel_order_request, get_order_request, new_order,
};
use plurex::{GatewayClient, PaperApiKeyCredential};

// endregion
fn plurex_cloud() -> Result<GatewayClient, Box<dyn Error>> {
    // region connect
    let client = GatewayClient::at("https://app.plurex.io")?;
    // endregion
    Ok(client)
}

// region setup
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    // endregion
    // PLUREX_GATEWAY is set where the examples are checked, to call a gateway instead.
    let client = match env::var("PLUREX_GATEWAY") {
        Ok(other) => GatewayClient::at(format!("http://{other}"))?,
        Err(_) => plurex_cloud()?,
    };

    // region connect

    for host in client.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items {
        println!("{} {:?} provider {}", host.id, host.kind, host.provider_id);
    }
    // endregion

    // region rules
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };

    let request = GetMarketRequest { host_id: "bybit-paper".into(), instrument: Some(btc_perp.clone()) };
    let market = client.hosts().get_market(request).await?.into_inner().market.unwrap_or_default();
    let limit = market.order_types.and_then(|types| types.limit).ok_or("the market takes no limit orders")?;
    let (prices, sizes) = (limit.price.unwrap_or_default(), limit.size.unwrap_or_default());

    println!("status {:?}", market.status);
    println!("tick {}", prices.increment);
    println!("size step {} min size {:?}", sizes.increment, sizes.min);
    // endregion

    // region submit
    let credential = PaperApiKeyCredential::new(
        "bybit-paper",
        &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
        &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
    )?;
    let mut account = client.account(&credential);

    let tick: BigDecimal = prices.increment.parse()?;
    let ticks = (BigDecimal::from(50000) / &tick).with_scale_round(0, RoundingMode::Down);

    let limit = new_order::Limit {
        size: sizes.min.unwrap_or(sizes.increment),
        price: (ticks * &tick).to_plain_string(),
        time_in_force: LimitOrderTif::Gtc.into(),
        post_only: Some(false),
    };
    let order = NewOrder {
        instrument: Some(btc_perp),
        side: OrderSide::Buy.into(),
        reduce_only: Some(false),
        r#type: Some(new_order::Type::Limit(limit)),
        ..Default::default()
    };
    let submitted = account.submit_order(SubmitOrderRequest { order: Some(order) }).await?.into_inner();
    let order = submitted.order.ok_or("no order came back")?;

    println!("submitted {} {:?}", order.id, order.state());
    // endregion

    // region read-and-cancel
    let by_id = get_order_request::ById { order_id: order.id.clone() };
    let request = GetOrderRequest { query: Some(get_order_request::Query::ById(by_id)) };
    let read = account.get_order(request.clone()).await?.into_inner().order.unwrap_or_default();
    println!("read {} {:?}", read.id, read.state());

    let by_id = cancel_order_request::ById { order_id: order.id.clone() };
    let command = Some(cancel_order_request::Command::ById(by_id));
    account.cancel_order(CancelOrderRequest { command }).await?;
    // endregion

    assert_eq!(read.id, order.id);
    let closed = account.get_order(request).await?.into_inner().order.unwrap_or_default();
    assert_eq!(closed.state(), OrderState::Cancelled);
    Ok(())
}
