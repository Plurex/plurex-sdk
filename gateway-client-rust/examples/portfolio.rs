//! Read an account: its balances, positions, margin and history, and set its leverage and position mode in one market.
//!
//! Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
//! PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper and has funds. The program
//! buys a little of one market and sells it again, so that the account has something to read.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!     cargo add bigdecimal
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::collections::{HashMap, HashSet};
use std::env;
use std::error::Error;
use std::time::{Duration, SystemTime};

use bigdecimal::BigDecimal;
use plurex::common::v1::{Instrument, OrderSide, instrument};
use plurex::execution::hosts::v1::{
    GetMarketStateRequest, ListClosedOrdersRequest, ListFillsRequest, ListMarginStatesRequest,
    ListOpenPositionsRequest, ListTransactionsRequest, ListWalletsRequest, MarketOrderTif, MarketSizing, NewOrder,
    Order, PositionMode, SetMarketLeverageRequest, SetMarketPositionModeRequest, SubmitOrderRequest, TransactionType,
    list_closed_orders_request, list_fills_request, market_leverage_setting, market_sizing, market_state, new_order,
};
use plurex::tonic::Status;
use plurex::{AccountClient, ApiKeyCredential, GatewayClient};

// endregion
// region paging
/// Every item of a paged listing. `call` asks for the page at a cursor.
async fn every<T>(
    mut call: impl AsyncFnMut(Option<String>) -> Result<(Vec<T>, Option<String>), Status>,
) -> Result<Vec<T>, Status> {
    let mut all = Vec::new();
    let mut cursor = None;
    loop {
        let (items, next) = call(cursor).await?;
        all.extend(items);
        cursor = next;
        if cursor.is_none() {
            return Ok(all);
        }
    }
}
// endregion

/// Trades two contracts of the market at once, and returns the order.
async fn market_order(
    account: &mut AccountClient,
    instrument: &Instrument,
    side: OrderSide,
    reduce_only: bool,
) -> Result<Order, Box<dyn Error>> {
    let order = NewOrder {
        instrument: Some(instrument.clone()),
        side: side.into(),
        reduce_only: Some(reduce_only),
        r#type: Some(new_order::Type::Market(new_order::Market {
            sizing: Some(MarketSizing { sizing: Some(market_sizing::Sizing::Size("2".into())) }),
            time_in_force: MarketOrderTif::Ioc.into(),
        })),
        ..Default::default()
    };
    let response = account.submit_order(SubmitOrderRequest { order: Some(order) }).await?.into_inner();
    Ok(response.order.ok_or("no order came back")?)
}

// region setup
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;

    // The credential names the provider and holds the key. The key decides which account a call is for.
    let credential = ApiKeyCredential::new(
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

    // A position to read.
    let bought = market_order(&mut account, &btc_perp, OrderSide::Buy, false).await?;

    // region wallets
    let wallets = every(async |cursor| {
        let page = account.list_wallets(ListWalletsRequest { cursor, ..Default::default() }).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    for wallet in &wallets {
        println!("{} {} {} {}", wallet.id, wallet.asset, wallet.total, wallet.available);
    }
    // endregion
    assert!(wallets.iter().any(|wallet| wallet.asset == "USDT"));

    // region positions
    let positions = every(async |cursor| {
        let page = account.list_open_positions(ListOpenPositionsRequest { cursor }).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    for position in &positions {
        let instrument = position.instrument.clone().unwrap_or_default();
        if let Some(long) = &position.long_side {
            println!("{} {} long {}", instrument.base, instrument.quote, long.size);
        }
        if let Some(short) = &position.short_side {
            println!("{} {} short {}", instrument.base, instrument.quote, short.size);
        }
    }
    // endregion
    let held = positions.iter().filter_map(|position| position.long_side.as_ref()).map(|long| long.size.as_str());
    assert!(held.eq(["2"]));

    // region margin
    let groups = every(async |cursor| {
        let page = account.list_margin_states(ListMarginStatesRequest { cursor }).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    for group in groups {
        println!("{} {} {} {}", group.margin_group_id, group.collateral_value, group.initial_margin, group.value_asset);
        if let Some(usage) = group.maintenance_margin_usage {
            println!("  maintenance margin usage {usage}");
        }
    }
    // endregion

    // region market-state
    let request = GetMarketStateRequest { instrument: Some(btc_perp.clone()) };
    let state = account.get_market_state(request).await?.into_inner().state.and_then(|state| state.state);
    match &state {
        Some(market_state::State::Derivative(derivative)) => {
            let collateral = derivative.collateral.clone().unwrap_or_default();
            println!("can open with {} {}", collateral.available, collateral.value_asset);
        }
        Some(market_state::State::Spot(spot)) => {
            let (base, quote) = (spot.base.clone().unwrap_or_default(), spot.quote.clone().unwrap_or_default());
            println!("holds {} base and {} quote", base.available, quote.available);
        }
        _ => {}
    }
    // endregion
    let Some(market_state::State::Derivative(derivative)) = state else { panic!("a perpetual is a derivative") };
    assert_eq!(derivative.position.and_then(|position| position.long_side).unwrap_or_default().size, "2");

    // Close the position first, because a host can refuse to change a market's settings while one is open.
    let sold = market_order(&mut account, &btc_perp, OrderSide::Sell, true).await?;
    let left = account.list_open_positions(ListOpenPositionsRequest::default()).await?.into_inner().items;
    assert!(left.is_empty());

    // region leverage-and-position-mode
    let request = SetMarketLeverageRequest { instrument: Some(btc_perp.clone()), leverage: "5".into() };
    let leverage = account.set_market_leverage(request).await?.into_inner().leverage_setting;
    let setting = leverage.and_then(|leverage| leverage.setting);
    if let Some(market_leverage_setting::Setting::Enabled(enabled)) = &setting {
        println!("leverage {}", enabled.leverage);
    }

    let request =
        SetMarketPositionModeRequest { instrument: Some(btc_perp.clone()), mode: PositionMode::Netting.into() };
    let mode = account.set_market_position_mode(request).await?.into_inner().mode();
    // endregion
    let enabled = market_leverage_setting::Enabled { leverage: "5".into() };
    assert_eq!(setting, Some(market_leverage_setting::Setting::Enabled(enabled)));
    assert_eq!(mode, PositionMode::Netting);

    // region closed-orders
    let after = SystemTime::now() - Duration::from_secs(65 * 60);
    let since = list_closed_orders_request::ByInstrumentAfter { instrument: Some(btc_perp), after: Some(after.into()) };
    let query = list_closed_orders_request::Query::ByInstrumentAfter(since);
    let orders = every(async |cursor| {
        let request = ListClosedOrdersRequest { cursor, query: Some(query.clone()) };
        let page = account.list_closed_orders(request).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    let closed: HashMap<_, _> = orders.into_iter().map(|order| (order.id.clone(), order)).collect();
    // endregion
    let ids: HashSet<_> = closed.keys().collect();
    assert_eq!(ids, HashSet::from([&bought.id, &sold.id]));

    let order_id = bought.id;
    // region fills
    let query = list_fills_request::Query::ByOrderId(list_fills_request::ByOrderId { order_id });
    let fills = every(async |cursor| {
        let request = ListFillsRequest { cursor, query: Some(query.clone()) };
        let page = account.list_fills(request).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    for fill in &fills {
        println!("{} {} {:?}", fill.price, fill.size, fill.fees);
    }
    // endregion
    assert!(fills.iter().map(|fill| fill.size.as_str()).eq(["2"]));

    // region every-fill
    let query = list_fills_request::Query::Global(list_fills_request::Global {});
    // endregion
    let fills = every(async |cursor| {
        let request = ListFillsRequest { cursor, query: Some(query.clone()) };
        let page = account.list_fills(request).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    let filled: HashSet<_> = fills.iter().map(|fill| &fill.order_id).collect();
    assert!(closed.keys().all(|id| filled.contains(id)));

    // region transactions
    let mut fees: HashMap<String, BigDecimal> = HashMap::new();
    let postings = every(async |cursor| {
        let page = account.list_transactions(ListTransactionsRequest { cursor }).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    for posting in postings {
        if posting.r#type() == TransactionType::TradingFee {
            let amount = posting.amount.unwrap_or_default();
            *fees.entry(amount.asset).or_default() += amount.value.parse::<BigDecimal>()?;
        }
    }
    // endregion
    assert!(fees["USDT"] < 0);
    println!("fees {}", fees["USDT"]);
    Ok(())
}
