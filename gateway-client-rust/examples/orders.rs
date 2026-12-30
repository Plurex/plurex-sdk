//! Place, find and cancel orders, and recover when a submit has no clear outcome.
//!
//! Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
//! PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!     cargo add bigdecimal
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;
use std::fmt;
use std::time::Duration;

use bigdecimal::{BigDecimal, RoundingMode};
use plurex::common::v1::{Instrument, OrderSide, instrument};
use plurex::execution::hosts::v1::{
    CancelAllOrdersRequest, CancelOrderRequest, CancelOrdersRequest, GetMarketRequest, GetOrderRequest, Host,
    LimitOrderTif, ListHostsRequest, ListOpenOrdersRequest, MarketOrderTif, MarketSizing, NewOrder, Order,
    SubmitOrderRequest, Trigger, TriggerCondition, TriggerReferencePrice, cancel_all_orders_request,
    cancel_order_request, cancel_orders_request, cancel_result, get_order_request, list_open_orders_request,
    market_sizing, market_status, new_order,
};
use plurex::tonic::{Code, Request};
use plurex::{AccountClient, GatewayClient, PaperApiKeyCredential};
use tokio::time::sleep;

// endregion
// region submit-and-reconcile
const UNCLEAR: [Code; 5] = [
    Code::Unavailable,      // UNAVAILABLE
    Code::DeadlineExceeded, // UPSTREAM_TIMEOUT
    Code::Unknown,          // UPSTREAM_FAILURE
    Code::Internal,         // UNEXPECTED_ERROR
    Code::Cancelled,        // your own deadline, or the call was cut off before its answer
];
const LOOKS: u32 = 5;

/// The order may have been placed. Do not submit it again before you know.
#[derive(Debug)]
struct OutcomeUnknown(String);

impl fmt::Display for OutcomeUnknown {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "the order {} may have been placed", self.0)
    }
}

impl Error for OutcomeUnknown {}

/// The request this host takes to find an order by its client order ID.
fn lookup(host: &Host, order: &NewOrder) -> Result<GetOrderRequest, Box<dyn Error>> {
    let can = host.capabilities.as_ref().and_then(|can| can.get_order).unwrap_or_default();
    let client_order_id = order.client_order_id().to_owned();
    let query = if can.supports_by_client_order_id {
        get_order_request::Query::ByClientOrderId(get_order_request::ByClientOrderId { client_order_id })
    } else if can.supports_by_client_order_id_for_instrument {
        get_order_request::Query::ByClientOrderIdForInstrument(get_order_request::ByClientOrderIdForInstrument {
            instrument: order.instrument.clone(),
            client_order_id,
        })
    } else {
        return Err("this host cannot find an order by its client order ID".into());
    };
    Ok(GetOrderRequest { query: Some(query) })
}

/// The request with a deadline of ten seconds.
fn timed<T>(message: T) -> Request<T> {
    let mut request = Request::new(message);
    request.set_timeout(Duration::from_secs(10));
    request
}

/// Submits an order that has a client order ID, and answers with the order. A state of Rejected with a size_traded of
/// zero means that it was not placed. A Status means that it was refused.
async fn submit(account: &mut AccountClient, host: &Host, order: NewOrder) -> Result<Order, Box<dyn Error>> {
    let request = lookup(host, &order)?;
    let client_order_id = order.client_order_id().to_owned();
    match account.submit_order(timed(SubmitOrderRequest { order: Some(order) })).await {
        Ok(response) => return Ok(response.into_inner().order.ok_or("no order came back")?),
        Err(failed) if !UNCLEAR.contains(&failed.code()) => return Err(failed.into()), // refused: it was not placed
        Err(_) => {}
    }
    for look in 0..LOOKS {
        sleep(Duration::from_secs(2u64.pow(look))).await;
        match account.get_order(timed(request.clone())).await {
            Ok(response) => return Ok(response.into_inner().order.ok_or("no order came back")?),
            // Whatever the lookup failed with, it says nothing about the order. Look again.
            Err(failed) => println!("lookup failed: {:?}", failed.code()),
        }
    }
    Err(OutcomeUnknown(client_order_id).into())
}
// endregion

// region setup
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;

    // The credential names the provider and holds the key. It is all that says which account a call is for.
    let credential = PaperApiKeyCredential::new(
        "bybit-paper",
        &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
        &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
    )?;
    let mut account = gateway.account(&credential);
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };
    // endregion

    // region rules
    let request = GetMarketRequest { host_id: "bybit-paper".into(), instrument: Some(btc_perp.clone()) };
    let market = gateway.hosts().get_market(request).await?.into_inner().market.unwrap_or_default();
    let status = market.status.and_then(|status| status.status);
    let rules = market.order_types.and_then(|types| types.limit);
    let (Some(market_status::Status::Open(_)), Some(rules)) = (status, rules) else {
        return Err("the market takes no limit orders now".into());
    };

    let tick: BigDecimal = rules.price.unwrap_or_default().increment.parse()?;
    let ticks = ("58000.123".parse::<BigDecimal>()? / &tick).with_scale_round(0, RoundingMode::Down);
    let price = (ticks * &tick).to_plain_string(); // an example price, on the tick
    let sizes = rules.size.unwrap_or_default();
    let size = sizes.min.unwrap_or(sizes.increment); // the least size, where the host publishes one
    let options = rules.options.unwrap_or_default();
    let post_only = options.supports_post_only;
    let takes_gtc = options.supported_time_in_force().any(|tif| tif == LimitOrderTif::Gtc);
    // endregion
    assert!(takes_gtc);

    // region submit-limit
    let limit = new_order::Limit { size, price, time_in_force: LimitOrderTif::Gtc.into(), post_only: Some(post_only) };
    let grid_buy = NewOrder {
        instrument: Some(btc_perp.clone()),
        side: OrderSide::Buy.into(),
        reduce_only: Some(false),
        client_order_id: Some("grid-buy-0041".into()),
        r#type: Some(new_order::Type::Limit(limit)),
        ..Default::default()
    };
    let request = SubmitOrderRequest { order: Some(grid_buy.clone()) };
    let order = account.submit_order(request).await?.into_inner().order.ok_or("no order came back")?;
    println!("{} {:?}", order.id, order.state());
    // endregion

    // region market-by-notional
    let buy_250_usdt = NewOrder {
        instrument: Some(Instrument {
            base: "BTC".into(),
            quote: "USDT".into(),
            r#type: Some(instrument::Type::Spot(instrument::Spot {})),
        }),
        side: OrderSide::Buy.into(),
        reduce_only: Some(false),
        r#type: Some(new_order::Type::Market(new_order::Market {
            sizing: Some(MarketSizing { sizing: Some(market_sizing::Sizing::Notional("250".into())) }),
            time_in_force: MarketOrderTif::Ioc.into(),
        })),
        ..Default::default()
    };
    // endregion

    // region trigger-market
    let stop = NewOrder {
        instrument: Some(btc_perp.clone()),
        side: OrderSide::Sell.into(),
        reduce_only: Some(true),
        client_order_id: Some("stop-0042".into()),
        r#type: Some(new_order::Type::TriggerMarket(new_order::TriggerMarket {
            sizing: Some(MarketSizing { sizing: Some(market_sizing::Sizing::Size("0.010".into())) }),
            time_in_force: MarketOrderTif::Ioc.into(),
            trigger: Some(Trigger {
                price: "64900".into(),
                condition: Some(TriggerCondition::RefPriceLte.into()),
                reference: Some(TriggerReferencePrice::Mark.into()),
            }),
        })),
        ..Default::default()
    };
    // endregion

    // region find
    let by_client_order_id = get_order_request::ByClientOrderId { client_order_id: "grid-buy-0041".into() };
    let query = get_order_request::Query::ByClientOrderId(by_client_order_id);
    let found = account.get_order(GetOrderRequest { query: Some(query) }).await?.into_inner().order;
    // endregion
    assert_eq!(found.map(|found| found.id).as_ref(), Some(&order.id));

    // region open-orders
    let by_instrument = list_open_orders_request::ByInstrument { instrument: Some(btc_perp.clone()) };
    let query = Some(list_open_orders_request::Query::ByInstrument(by_instrument));
    let open = account.list_open_orders(ListOpenOrdersRequest { query, cursor: None }).await?.into_inner();
    for open_order in open.items {
        println!("{} {:?} {}", open_order.id, open_order.state(), open_order.size_traded);
    }
    // endregion

    // region cancel
    let by_id = cancel_order_request::ById { order_id: order.id };
    let command = Some(cancel_order_request::Command::ById(by_id));
    account.cancel_order(CancelOrderRequest { command }).await?;

    let by_client_order_ids = cancel_orders_request::ByClientOrderIds {
        client_order_ids: vec!["grid-buy-0041".into(), "grid-buy-0042".into()],
    };
    let command = Some(cancel_orders_request::Command::ByClientOrderIds(by_client_order_ids));
    for cancelled in account.cancel_orders(CancelOrdersRequest { command }).await?.into_inner().results {
        if let Some(cancel_result::Result::Failed(failed)) = cancelled.result {
            println!("{} {}", cancelled.identifier, failed.error.unwrap_or_default().code);
        }
    }

    let by_instrument = cancel_all_orders_request::ByInstrument { instrument: Some(btc_perp) };
    let command = Some(cancel_all_orders_request::Command::ByInstrument(by_instrument));
    account.cancel_all_orders(CancelAllOrdersRequest { command }).await?;
    // endregion

    // The order types that are only built above are built as the contract has them.
    assert!(matches!(buy_250_usdt.r#type, Some(new_order::Type::Market(_))));
    assert!(matches!(stop.r#type, Some(new_order::Type::TriggerMarket(_))));

    let hosts = gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items;
    let host = hosts.iter().find(|host| host.id == "bybit-paper").ok_or("the gateway has no bybit-paper")?;
    let next = NewOrder { client_order_id: Some("grid-buy-0043".into()), ..grid_buy };
    let placed = submit(&mut account, host, next).await?;
    println!("placed {}", placed.id);
    let by_id = cancel_order_request::ById { order_id: placed.id };
    let command = Some(cancel_order_request::Command::ById(by_id));
    account.cancel_order(CancelOrderRequest { command }).await?;
    Ok(())
}
