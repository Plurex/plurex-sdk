//! Follow an account's orders and the postings to its balances on its two streams, reconciling with a read when a
//! stream opens. It runs until it is stopped.
//!
//! Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
//! PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds. The program
//! places one small market order, so that both streams have something to report.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::collections::{HashMap, HashSet};
use std::env;
use std::error::Error;
use std::time::Duration;

use plurex::common::v1::{Instrument, OrderSide, instrument};
use plurex::execution::hosts::v1::{
    GetOrderRequest, ListTransactionsRequest, MarketOrderTif, MarketSizing, NewOrder, Order, OrderState,
    SubmitOrderRequest, SubscribeToOrdersRequest, SubscribeToTransactionsRequest, Transaction, get_order_request,
    market_sizing, new_order, subscribe_to_orders_response, subscribe_to_transactions_response,
};
use plurex::tonic::{Code, Status};
use plurex::{AccountClient, GatewayClient, PaperApiKeyCredential};
use tokio::time::sleep;

// endregion
// region orders
/// The account's open orders, and the IDs of orders that closed while no stream was open.
#[derive(Default)]
struct Orders {
    open: HashMap<String, Order>,
    to_read: HashSet<String>,
}

impl Orders {
    async fn read_closed(&mut self, account: &mut AccountClient, order_id: String) {
        let query = get_order_request::Query::ById(get_order_request::ById { order_id: order_id.clone() });
        match account.get_order(GetOrderRequest { query: Some(query) }).await {
            Ok(response) => {
                self.to_read.remove(&order_id);
                println!("while away {order_id} {:?}", response.into_inner().order.unwrap_or_default().state());
            }
            // The other orders are still followed. This one is read again at the next reset, unless the host does not
            // have it.
            Err(failed) => {
                println!("could not read {order_id} {:?}", failed.code());
                if failed.code() == Code::NotFound {
                    self.to_read.remove(&order_id);
                }
            }
        }
    }

    /// Follows the orders until the stream ends.
    async fn follow(&mut self, account: &mut AccountClient) -> Result<(), Status> {
        use subscribe_to_orders_response::Message;

        let mut stream = account.subscribe_to_orders(SubscribeToOrdersRequest {}).await?.into_inner();
        while let Some(response) = stream.message().await? {
            match response.message {
                Some(Message::Reset(now)) => {
                    self.to_read.extend(self.open.drain().map(|(id, _)| id));
                    for order in now.orders {
                        self.to_read.remove(&order.id);
                        self.open.insert(order.id.clone(), order);
                    }
                    for order_id in self.to_read.clone() {
                        self.read_closed(account, order_id).await;
                    }
                }
                Some(Message::Update(update)) => {
                    let order = update.order.unwrap_or_default();
                    println!("{:?} {} {:?}", update.change, order.id, order.state());
                    if matches!(order.state(), OrderState::Pending | OrderState::Live) {
                        self.open.insert(order.id.clone(), order);
                    } else {
                        self.open.remove(&order.id);
                    }
                }
                None => {}
            }
        }
        Ok(())
    }
}

async fn follow_orders(mut account: AccountClient) -> Result<(), Status> {
    // With one of these statuses, opening the stream again does not help.
    let r#final = [Code::Unauthenticated, Code::PermissionDenied, Code::Unimplemented, Code::NotFound];
    let mut orders = Orders::default();
    loop {
        match orders.follow(&mut account).await {
            Err(ended) if r#final.contains(&ended.code()) => return Err(ended),
            _ => sleep(Duration::from_secs(1)).await,
        }
    }
}
// endregion

// region transactions
fn apply(seen: &mut HashSet<String>, posting: Transaction) {
    if seen.insert(posting.id.clone()) {
        let amount = posting.amount.unwrap_or_default();
        println!("{} {} {}", posting.id, amount.value, amount.asset);
    }
}

async fn follow_transactions(mut account: AccountClient) -> Result<(), Status> {
    use subscribe_to_transactions_response::Message;

    let mut seen = HashSet::new(); // the IDs of the postings applied
    let mut stream = account.subscribe_to_transactions(SubscribeToTransactionsRequest {}).await?.into_inner();
    while let Some(response) = stream.message().await? {
        match response.message {
            Some(Message::Opened(_)) => {
                let mut cursor = None;
                loop {
                    let page = account.list_transactions(ListTransactionsRequest { cursor }).await?.into_inner();
                    page.items.into_iter().for_each(|posting| apply(&mut seen, posting));
                    cursor = page.next_cursor;
                    if cursor.is_none() {
                        break;
                    }
                }
            }
            Some(Message::Transaction(posting)) => apply(&mut seen, posting),
            None => {}
        }
    }
    Ok(())
}
// endregion

/// Buys a little of one market at once: an order for one stream, and its fee for the other.
async fn trade(mut account: AccountClient) -> Result<(), Status> {
    sleep(Duration::from_secs(2)).await; // both streams have had time to open
    let order = NewOrder {
        instrument: Some(Instrument {
            base: "BTC".into(),
            quote: "USDT".into(),
            r#type: Some(instrument::Type::Perp(instrument::Perp {})),
        }),
        side: OrderSide::Buy.into(),
        reduce_only: Some(false),
        r#type: Some(new_order::Type::Market(new_order::Market {
            sizing: Some(MarketSizing { sizing: Some(market_sizing::Sizing::Size("2".into())) }),
            time_in_force: MarketOrderTif::Ioc.into(),
        })),
        ..Default::default()
    };
    account.submit_order(SubmitOrderRequest { order: Some(order) }).await?;
    Ok(())
}

// region setup
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;

    // The credential names the provider and holds the key. The key decides which account a call is for. You give it to
    // a stream once, when you open the stream.
    let credential = PaperApiKeyCredential::new(
        "bybit-paper",
        &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
        &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
    )?;
    let account = gateway.account(&credential);
    // endregion

    tokio::try_join!(follow_orders(account.clone()), follow_transactions(account.clone()), trade(account))?;
    Ok(())
}
