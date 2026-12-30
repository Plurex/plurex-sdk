//! Read a venue's markets, and their books, prices, funding and candles.
//!
//! Start a gateway that has a venue's plugin first. This example needs no API key, because the venue bybit takes none.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!     cargo add bigdecimal
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;
use std::time::{Duration, SystemTime};

use bigdecimal::BigDecimal;
use plurex::GatewayClient;
use plurex::common::v1::{Instrument, InstrumentType, instrument};
use plurex::execution::venues::v1::{
    CandleInterval, GetIndicativeFundingRequest, GetMarketRequest, GetOrderBookL2Request, GetPriceRequest,
    ListCandlesRequest, ListMarketsRequest, ListVenuesRequest, PriceKind, list_candles_request, market_status,
};
use plurex::tonic::Status;

// endregion
// region venues-and-markets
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

// region setup
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    // region venues-and-markets
    let venues = every(async |cursor| {
        let page = gateway.venues().list_venues(ListVenuesRequest { cursor }).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    for venue in &venues {
        let groups: Vec<_> = venue.stream_groups.iter().map(|group| &group.id).collect();
        println!("{} {groups:?}", venue.id);
    }

    let perps = ListMarketsRequest {
        venue_id: "bybit".into(),
        quote: Some("USDT".into()),
        types: vec![InstrumentType::Perp.into()],
        ..Default::default()
    };
    let markets = every(async |cursor| {
        let request = ListMarketsRequest { cursor, ..perps.clone() };
        let page = gateway.venues().list_markets(request).await?.into_inner();
        Ok((page.items, page.next_cursor))
    })
    .await?;
    for market in markets {
        println!("{} {:?}", market.symbol, market.status);
    }
    // endregion

    // region check
    let btc_spot = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Spot(instrument::Spot {})),
    };
    let request = GetMarketRequest { venue_id: "bybit".into(), instrument: Some(btc_spot) };
    let market = gateway.venues().get_market(request).await?.into_inner().market.unwrap_or_default();
    let data = market.data.unwrap_or_default();

    println!("{}", data.order_book_l2.is_some_and(|spec| spec.get_source.is_some()));
    println!("{}", data.prices.is_some_and(|prices| prices.index.is_some()));
    println!("{:?}", data.order_book_l1.unwrap_or_default().subscribe_source());
    // endregion
    let status = market.status.and_then(|status| status.status);
    assert!(matches!(status, Some(market_status::Status::Trading(_))));

    // region reads
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };

    let request = GetOrderBookL2Request { venue_id: "bybit".into(), instrument: Some(btc_perp.clone()) };
    let book = gateway.venues().get_order_book_l2(request).await?.into_inner().order_book.unwrap_or_default();
    if let (Some(bid), Some(ask)) = (book.bids.first(), book.asks.first()) {
        println!("best bid {} best ask {} levels {}", bid.price, ask.price, book.bids.len());
    }

    let request =
        GetPriceRequest { venue_id: "bybit".into(), instrument: Some(btc_perp.clone()), kind: PriceKind::Mark.into() };
    let mark = gateway.venues().get_price(request).await?.into_inner().price.unwrap_or_default();
    if let (Some(price), Some(observed_at)) = (&mark.price, &mark.observed_at) {
        println!("mark {price} observed {observed_at}");
    }
    // endregion
    assert!(book.bids[0].price.parse::<BigDecimal>()? < book.asks[0].price.parse::<BigDecimal>()?);
    assert!(mark.price.is_some());

    let mut funded = 0;
    // region funding
    for venue in &venues {
        let request = GetMarketRequest { venue_id: venue.id.clone(), instrument: Some(btc_perp.clone()) };
        let market = gateway.venues().get_market(request).await?.into_inner().market.unwrap_or_default();
        let request = GetIndicativeFundingRequest { venue_id: venue.id.clone(), instrument: Some(btc_perp.clone()) };
        let funding = gateway.venues().get_indicative_funding(request).await?.into_inner().funding;
        let interval = market.funding_terms.and_then(|terms| terms.interval);
        if let (Some(rate), Some(interval)) = (funding.and_then(|funding| funding.rate), interval) {
            let per_day = rate.parse::<BigDecimal>()? * 86400 / interval.seconds;
            println!("{} {rate} every {} h = {per_day} a day", venue.id, interval.seconds / 3600);
            // endregion
            funded += 1;
            // region funding
        }
    }
    // endregion
    assert!(funded > 0);

    // region candles
    let before = SystemTime::now() - Duration::from_secs(60 * 60);
    let query = list_candles_request::ByInstrumentBefore { instrument: Some(btc_perp), before: Some(before.into()) };
    let request = ListCandlesRequest {
        venue_id: "bybit".into(),
        price_kind: PriceKind::Traded.into(),
        interval: CandleInterval::Hour1.into(),
        query: Some(list_candles_request::Query::ByInstrumentBefore(query)),
        cursor: None,
    };
    let candles = gateway.venues().list_candles(request).await?.into_inner().items;
    for candle in candles.iter().take(3) {
        let start = candle.start_at.unwrap_or_default();
        println!("{start} {} {} {} {}", candle.open, candle.high, candle.low, candle.close);
    }
    // endregion
    let last = candles[0].end_at.ok_or("a candle has an end")?;
    assert!(SystemTime::try_from(last)? <= before);
    Ok(())
}
