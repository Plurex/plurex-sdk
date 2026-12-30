//! Follow a venue's trades and candles, then keep an order book from its stream.
//!
//! It runs until it is stopped: it keeps the book for as long as it is left to, and opens the stream again when it
//! ends.
//!
//! Start a gateway that has a venue's plugin first. This example needs no API key, because the venue bybit takes none.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!     cargo add bigdecimal
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::collections::{BTreeMap, HashSet, VecDeque};
use std::env;
use std::error::Error;
use std::time::{Duration, SystemTime};

use bigdecimal::BigDecimal;
use plurex::GatewayClient;
use plurex::common::v1::{Instrument, instrument};
use plurex::execution::venues::v1::{
    Candle, CandleInterval, GetOrderBookL2Request, OrderBookLevel, PriceKind, SubscribeToCandlesRequest,
    SubscribeToOrderBookL2sRequest, SubscribeToTradesRequest, Trade, subscribe_to_candles_response,
    subscribe_to_order_book_l2s_response, subscribe_to_trades_response,
};
use plurex::tonic::{Code, Status};
use tokio::time::sleep;

// endregion
// region order-book
type Side = BTreeMap<BigDecimal, String>; // price -> total size at that price

fn apply(side: &mut Side, levels: Vec<OrderBookLevel>) -> Result<(), Box<dyn Error>> {
    for level in levels {
        let price: BigDecimal = level.price.parse()?;
        if level.size.parse::<BigDecimal>()? == 0 {
            side.remove(&price);
        } else {
            side.insert(price, level.size);
        }
    }
    Ok(())
}

/// Keeps the book until the stream ends.
async fn keep_book(gateway: &GatewayClient, request: SubscribeToOrderBookL2sRequest) -> Result<(), Box<dyn Error>> {
    use subscribe_to_order_book_l2s_response::Message;

    let (mut bids, mut asks) = (Side::new(), Side::new());
    let mut stream = gateway.venues().subscribe_to_order_book_l2s(request).await?.into_inner();
    while let Some(response) = stream.message().await? {
        let changed = match response.message {
            Some(Message::Reset(book)) => {
                bids.clear(); // the whole book: drop what was held
                asks.clear();
                book
            }
            Some(Message::Update(book)) => book,
            None => continue,
        };
        apply(&mut bids, changed.bids)?;
        apply(&mut asks, changed.asks)?;
        let (bid, ask) = (bids.last_key_value(), asks.first_key_value());
        println!("bid {:?} ask {:?}", bid.map(|(price, _)| price.to_string()), ask.map(|(price, _)| price.to_string()));
    }
    Ok(())
}
// endregion

// region setup
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };
    // endregion

    // The page shows the order book first. It is last here, because it never ends: each of the two streams before it is
    // left once it has had an update.

    // region trades
    let mut recent: Vec<Trade> = Vec::new(); // the market's recent trades, oldest first

    let request = SubscribeToTradesRequest { venue_id: "bybit".into(), instruments: vec![btc_perp.clone()] };
    let mut stream = gateway.venues().subscribe_to_trades(request).await?.into_inner();
    while let Some(response) = stream.message().await? {
        match response.message {
            // The recent trades: they replace what was held.
            Some(subscribe_to_trades_response::Message::Reset(held)) => recent = held.trades,
            // New trades: add each one not already held.
            Some(subscribe_to_trades_response::Message::Update(new)) => {
                let held: HashSet<_> = recent.iter().filter_map(|trade| trade.id.clone()).collect();
                let is_new = |trade: &Trade| trade.id.as_ref().is_none_or(|id| !held.contains(id));
                recent.extend(new.trades.into_iter().filter(is_new));
                // endregion
                break;
                // region trades
            }
            None => {}
        }
    }
    // endregion
    let ids: HashSet<_> = recent.iter().map(|trade| &trade.id).collect();
    assert!(ids.len() > 1 && ids.len() == recent.len());
    println!("trades {}", recent.len());

    // region candles
    let mut candles: VecDeque<Candle> = VecDeque::new(); // oldest first: the last is the one now forming

    let request = SubscribeToCandlesRequest {
        venue_id: "bybit".into(),
        instruments: vec![btc_perp.clone()],
        price_kind: PriceKind::Traded.into(),
        interval: CandleInterval::Minute1.into(), // one of the market's supported_subscribe_intervals
    };
    let mut stream = gateway.venues().subscribe_to_candles(request).await?.into_inner();
    while let Some(response) = stream.message().await? {
        match response.message {
            // The recent candles: they replace what was held.
            Some(subscribe_to_candles_response::Message::Reset(held)) => candles = held.candles.into(),
            Some(subscribe_to_candles_response::Message::Update(new)) => {
                for candle in new.candles {
                    // The candle now forming has changed, or it is complete and this is the next one.
                    if candles.back().is_some_and(|last| last.start_at == candle.start_at) {
                        candles.pop_back();
                    }
                    candles.push_back(candle);
                }
                // endregion
                break;
                // region candles
            }
            None => {}
        }
    }
    // endregion
    let starts: Vec<_> = candles.iter().map(|candle| candle.start_at.map(|start| start.seconds)).collect();
    assert!(!starts.is_empty() && starts.is_sorted_by(|a, b| a < b));
    println!("candles {}", candles.len());

    let request = GetOrderBookL2Request { venue_id: "bybit".into(), instrument: Some(btc_perp.clone()) };
    let book = gateway.venues().get_order_book_l2(request).await?.into_inner().order_book.unwrap_or_default();
    // region behind
    let received_at = SystemTime::try_from(book.received_at.ok_or("a book has a time")?)?;
    let behind = SystemTime::now().duration_since(received_at).unwrap_or_default(); // by your clock
    // endregion
    assert!(behind < Duration::from_secs(60));

    // region order-book
    // Statuses that opening the stream again does not change.
    let r#final = [Code::InvalidArgument, Code::Unimplemented, Code::Unauthenticated, Code::NotFound];
    let request = SubscribeToOrderBookL2sRequest { venue_id: "bybit".into(), instruments: vec![btc_perp] };

    loop {
        if let Err(ended) = keep_book(&gateway, request.clone()).await {
            match ended.downcast_ref::<Status>() {
                Some(status) if !r#final.contains(&status.code()) => {}
                _ => return Err(ended),
            }
        }
        sleep(Duration::from_secs(1)).await; // then open another, which starts with a reset
    }
    // endregion
}
