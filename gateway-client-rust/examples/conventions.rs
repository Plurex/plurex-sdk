//! The conventions of the contract, each on a real message: optional fields, enums, variants, decimals, times and
//! paging.
//!
//! Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
//! PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper. It reads the account and
//! places no order.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!     cargo add bigdecimal
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::collections::HashMap;
use std::env;
use std::error::Error;

use bigdecimal::BigDecimal;
use plurex::common::v1::{Instrument, instrument};
use plurex::execution::hosts::v1::subscribe_to_orders_response::Message;
use plurex::execution::hosts::v1::{
    GetOrderRequest, ListClosedOrdersRequest, ListFillsRequest, ListMarketsRequest, ListOpenOrdersRequest, OrderState,
    SubscribeToOrdersRequest, get_order_request, list_closed_orders_request, list_fills_request,
    list_open_orders_request,
};
use plurex::{GatewayClient, PaperApiKeyCredential};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;

    let credential = PaperApiKeyCredential::new(
        "bybit-paper",
        &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
        &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
    )?;
    let mut account = gateway.account(&credential);
    let btc_spot = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Spot(instrument::Spot {})),
    };
    // endregion

    let by_instrument = list_closed_orders_request::ByInstrument { instrument: Some(btc_spot.clone()) };
    let query = Some(list_closed_orders_request::Query::ByInstrument(by_instrument));
    let closed = account.list_closed_orders(ListClosedOrdersRequest { query, cursor: None }).await?.into_inner();
    for order in closed.items {
        // region optional
        if let Some(average_price) = &order.average_price {
            let average: BigDecimal = average_price.parse()?;
            println!("{} traded at {average}", order.id);
        }
        // endregion

        // region enums
        match order.state() {
            OrderState::Filled => println!("{} is filled", order.id),
            OrderState::Pending | OrderState::Live => {}
            // A state this client does not know is Unspecified.
            _ => println!("{} is closed, or in a state this client does not know", order.id),
        }
        // endregion
    }

    let mut orders = HashMap::new();
    let mut started_with_a_reset = false;
    let mut stream = account.subscribe_to_orders(SubscribeToOrdersRequest {}).await?.into_inner();
    if let Some(response) = stream.message().await? {
        // region variants
        match response.message {
            Some(Message::Reset(open)) => {
                orders = open.orders.into_iter().map(|order| (order.id.clone(), order)).collect();
                // endregion
                started_with_a_reset = true;
                // region variants
            }
            Some(Message::Update(update)) => {
                if let Some(order) = update.order {
                    orders.insert(order.id.clone(), order);
                }
            }
            None => {} // a variant this client does not know
        }
        // endregion
    }
    drop(stream); // dropping the stream closes it
    assert!(started_with_a_reset); // a stream of orders starts with a reset
    println!("{} orders are open", orders.len());

    // region request-variant
    let by_client_order_id = get_order_request::ByClientOrderId { client_order_id: "my-order-1".into() };
    let request = GetOrderRequest { query: Some(get_order_request::Query::ByClientOrderId(by_client_order_id)) };
    // endregion
    assert!(matches!(request.query, Some(get_order_request::Query::ByClientOrderId(_))));

    let query = Some(list_open_orders_request::Query::Global(list_open_orders_request::Global {}));
    account.list_open_orders(ListOpenOrdersRequest { query, cursor: None }).await?;

    let by_instrument = list_fills_request::ByInstrument { instrument: Some(btc_spot) };
    let query = Some(list_fills_request::Query::ByInstrument(by_instrument));
    let fills = account.list_fills(ListFillsRequest { query, cursor: None }).await?.into_inner();
    for fill in fills.items {
        // region decimals
        let notional = fill.price.parse::<BigDecimal>()? * fill.size.parse::<BigDecimal>()?;
        // endregion
        let executed_at = fill.executed_at.ok_or("a fill has a time")?;
        println!("{} traded {notional} at {executed_at}", fill.order_id);
    }

    // region paging
    let mut cursor = None;
    loop {
        let request = ListMarketsRequest { host_id: "bybit".into(), cursor, ..Default::default() };
        let page = gateway.hosts().list_markets(request).await?.into_inner();
        for market in page.items {
            println!("{}", market.symbol);
        }
        cursor = page.next_cursor;
        if cursor.is_none() {
            break;
        }
    }
    // endregion
    Ok(())
}
